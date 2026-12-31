// SPDX-License-Identifier: AGPL-3.0-only
package org.openavm.userspace

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.ImageView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openavm.BuildConfig
import org.openavm.userspace.AppOsInputMotion.Point

private const val TAG = "OpenAvmInput"
private const val HOST = "APPOS_GFX_HOST"

// AppOS 534fd482 gfxwire::Header. The kernel sets arg to its own pid.
internal fun validAppOsInputPeer(header: ByteArray, pid: Int, uid: Int, ownUid: Int): Boolean {
    if (header.size != 16 || pid <= 0 || uid != ownUid || uid < 0) return false
    val wire = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
    return wire.int == 0x58464741 && wire.int == 1 && wire.long == pid.toLong()
}

internal fun appOsInputAxis(value: Float, start: Int, size: Int): Float? {
    val offset = value - start
    if (!value.isFinite() || size < 1 || offset < 0f || offset >= size) return null
    return (offset / (size - 1).coerceAtLeast(1)).coerceAtMost(1f)
}

// A bounded wait keeps cancellation effective even before the kernel connects.
internal suspend fun awaitAppOsFd(fd: FileDescriptor, event: Int, deadline: Long) {
    val poll = StructPollfd().apply {
        this.fd = fd
        events = event.toShort()
    }
    val fds = arrayOf(poll)
    while (true) {
        currentCoroutineContext().ensureActive()
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) throw IOException("Guest socket timeout")
        if (Os.poll(fds, remaining.coerceAtMost(100).toInt()) == 0) continue
        if (poll.revents.toInt() and event == 0) throw IOException("Guest socket closed")
        return
    }
}

private suspend fun LocalSocket.transfer(bytes: ByteArray, write: Boolean) {
    val fd = fileDescriptor
    val deadline = SystemClock.elapsedRealtime() + 1000
    var done = 0
    while (done < bytes.size) {
        awaitAppOsFd(fd, if (write) OsConstants.POLLOUT else OsConstants.POLLIN, deadline)
        val n = if (write) Os.write(fd, bytes, done, bytes.size - done)
        // LocalSocket reads SCM_RIGHTS alongside the authenticated hello.
        else inputStream.read(bytes, done, bytes.size - done)
        if (n <= 0) throw IOException("Touch socket EOF")
        done += n
    }
}

private suspend fun LocalSocket.exchange(
    runId: String,
    onInput: ((AppOsInput?) -> Unit)?,
    onDisplay: ((String, Bitmap, AppOsFramePath) -> Unit)?,
    screen: AppOsScreen,
) {
    val peer = peerCredentials
    if (peer.uid != Process.myUid()) throw IOException("Unexpected touch peer")
    val fd = fileDescriptor
    val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
    Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
    val header = ByteArray(16)
    val buffers = try {
        transfer(header, write = false)
        val files = ancillaryFileDescriptors.orEmpty()
        try {
            if (!validAppOsInputPeer(header, peer.pid, peer.uid, Process.myUid()) || files.size > 1) {
                throw IOException("Invalid touch header")
            }
            files.singleOrNull()?.let { file ->
                if (!OsConstants.S_ISSOCK(Os.fstat(file).st_mode)) {
                    throw IOException("Invalid Guest buffer channel")
                }
                Os.fcntlInt(file, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
                ParcelFileDescriptor.dup(file)
            }
        } finally {
            files.forEach(Os::close)
        }
    } finally {
        // Also dispose of a descriptor attached to an incomplete hello.
        ancillaryFileDescriptors?.forEach(Os::close)
    }
    // One reader and one writer share only this authenticated, non-blocking fd.
    buffers.use {
        coroutineScope {
            val input = onInput?.let { AppOsInput(runId, screen) }
            val display = onDisplay?.let { launch { receiveAppOsDisplay(fd, buffers, runId, screen, input, it) } }
            if (onInput == null || input == null) return@coroutineScope
            try {
                withContext(Dispatchers.Main.immediate) { onInput(input) }
                while (true) transfer(input.nextBatch() ?: break, write = true)
            } finally {
                display?.cancel()
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    input.stop()
                    onInput(null)
                }
            }
        }
    }
}

/** Opt in only on the live init call. Receive pixels only after authenticating the kernel. */
internal suspend fun <T> withAppOsInput(
    builder: ProcessBuilder,
    runId: String,
    onInput: ((AppOsInput?) -> Unit)?,
    onDisplay: ((String, Bitmap, AppOsFramePath) -> Unit)? = null,
    screen: AppOsScreen = AppOsScreen.LEGACY,
    run: suspend () -> T,
): T {
    if (onInput == null && onDisplay == null) return run()
    check(BuildConfig.APPOS_RUNTIME && BuildConfig.DEBUG && runId.isNotBlank())
    return withContext(Dispatchers.IO) {
        val name = "openavm.input." + UUID.randomUUID().toString().replace("-", "")
        check(HOST !in builder.environment())
        LocalServerSocket(name).use { listener ->
            val worker = launch {
                try {
                    awaitAppOsFd(listener.fileDescriptor, OsConstants.POLLIN, SystemClock.elapsedRealtime() + 20_000)
                    listener.accept().use { socket ->
                        socket.exchange(runId, onInput, onDisplay, screen)
                    }
                } catch (e: IOException) {
                    if (isActive) Log.e(TAG, "Guest stream stopped", e)
                } catch (e: ErrnoException) {
                    if (isActive) Log.e(TAG, "Guest socket failed", e)
                }
            }
            try {
                builder.environment()[HOST] = name
                run()
            } finally {
                builder.environment().remove(HOST)
                worker.cancel()
                withContext(NonCancellable) { worker.join() }
            }
        }
    }
}

/** One main-thread producer, one socket writer. Only the wake-up signal is conflated. */
internal class AppOsInputQueue {
    private val batches = ArrayDeque<ByteArray>(32)
    private val ready = Channel<Unit>(Channel.CONFLATED)
    private var tailIsMove = false
    private var stopped = false

    fun offer(batch: ByteArray, move: Boolean = false): Boolean {
        synchronized(batches) {
            if (stopped) return false
            // A MOVE describes every active finger. Once backlogged, replace only a
            // consecutive MOVE, leaving space for ten lifts and other transitions.
            if (move && tailIsMove && batches.size >= 12) {
                batches[batches.lastIndex] = batch
                return true
            }
            if (batches.size >= 32) return false
            batches.addLast(batch)
            tailIsMove = move
            if (batches.size > 1) return true
        }
        return ready.trySend(Unit).isSuccess
    }

    suspend fun next(): ByteArray? {
        while (true) {
            synchronized(batches) { batches.removeFirstOrNull()?.let { return it } }
            if (ready.receiveCatching().isClosed) return null
        }
    }

    fun cancel() {
        synchronized(batches) {
            stopped = true
            batches.clear()
        }
        ready.cancel()
    }
}

/** Preserve positions sampled on pointer transitions, including a drag with no MOVE. */
internal class AppOsTouchReports {
    private val motion = AppOsInputMotion()
    private var last = emptyList<Point>()
    val active get() = motion.active
    fun keyTap(key: GuestKey) = motion.keyTap(key)

    fun cancel(): ByteArray? {
        last = emptyList()
        return motion.cancel()
    }

    fun encode(action: Int, index: Int, points: List<Point>): ByteArray? {
        val point = points.getOrNull(index) ?: return null
        if (action == MotionEvent.ACTION_MOVE) return motion.move(points)?.also { last = points }
        val down = when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP -> {
                if (points.size != 1) return null
                action == MotionEvent.ACTION_DOWN
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                if (points.size !in 2..10) return null
                action == MotionEvent.ACTION_POINTER_DOWN
            }
            else -> return null
        }
        if (!point.valid()) return null
        val others = points.filterIndexed { i, _ -> i != index }
        val before = if (down) others else points
        if (before.size != last.size) return null
        // Validate the complete pre-transition contact set, in any pointer order.
        // A lift alone normally zeros pressure and must not add a spurious MOVE.
        val update = if (before.isEmpty()) null else motion.move(before) ?: return null
        val moved = before.any { sample ->
            val old = last.firstOrNull { it.id == sample.id } ?: return null
            old.x != sample.x || old.y != sample.y || (sample.id != point.id && old.pressure != sample.pressure)
        }
        val edge = if (down) motion.down(point.id, point.x, point.y, point.pressure) else motion.up(point.id)
        if (edge == null) return null
        last = if (down) points else others
        // Keep the pair in one queue entry but respect the kernel's per-SYN_REPORT limit.
        return if (moved && update != null) update + edge else edge
    }
}

/** Only an attached, focused view showing this run can emit Guest gestures. */
internal class AppOsInput(
    val runId: String, private val screen: AppOsScreen, private val direct: Boolean = false,
) {
    private val pending = AppOsInputQueue()
    internal suspend fun nextBatch() = pending.next()
    private val motion = AppOsTouchReports()
    private var binding: Binding? = null
    private var stopped = false
    private var lastPowerKey: Long? = null
    private var blackFrame: Bitmap? = null
    // SurfaceView reuses its Surface object after destruction. Compare the
    // attachment itself, so a late frame cannot hide a newer fallback view.
    internal class Attachment(val surface: Surface)
    private val attachments = MutableStateFlow<Attachment?>(null)
    internal val displaySurfaces = attachments.asStateFlow()
    internal val desktopPosts = MutableStateFlow<DesktopPosts?>(null)
    internal val displaySurface: Attachment? get() = attachments.value

    fun attachSurface(surface: Surface): AutoCloseable {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = Attachment(surface)
        if (!stopped) attachments.value = current
        return AutoCloseable { attachments.compareAndSet(current, null) }
    }

    internal fun onFrame(image: Bitmap, black: Boolean, surface: Attachment? = null) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (surface != null && surface !== displaySurface) return
        blackFrame = if (!stopped && black) image else null
        binding?.view?.imageAlpha = if (surface != null) 0 else 255
    }

    fun keyTap(frameRunId: String, key: GuestKey) {
        check(Looper.myLooper() == Looper.getMainLooper())
        val current = binding ?: return
        val now = SystemClock.elapsedRealtime()
        if (stopped || frameRunId != runId || motion.active ||
            !current.view.hasWindowFocus() || !current.view.isShown ||
            !current.owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            (key == GuestKey.POWER && lastPowerKey?.let { now - it < 1_000 } == true)
        ) return
        if (key == GuestKey.POWER) lastPowerKey = now
        submit(motion.keyTap(key))
    }

    internal fun stop() {
        check(Looper.myLooper() == Looper.getMainLooper())
        stopped = true
        attachments.value = null
        blackFrame = null
        binding?.close()
        pending.cancel()
    }

    private fun submit(batch: ByteArray?, move: Boolean = false) {
        if (batch != null && !stopped && !pending.offer(batch, move)) {
            // Dropping a release can leave fingers down. Disconnect instead so
            // the kernel releases every active slot, including half-sent reports.
            Log.e(TAG, "Touch queue unavailable, disconnecting")
            stop()
        }
    }

    fun bind(view: ImageView, frameRunId: String, bitmap: Bitmap?, owner: LifecycleOwner): AutoCloseable {
        check(Looper.myLooper() == Looper.getMainLooper())
        val drawable = view.drawable
        if (stopped || frameRunId != runId || owner.lifecycle.currentState == Lifecycle.State.DESTROYED ||
            drawable == null || direct != (bitmap == null) || bitmap?.isRecycled == true ||
            (drawable as? BitmapDrawable)?.bitmap !== bitmap
        ) {
            binding?.close()
            return AutoCloseable {}
        }
        // A new frame of the same display must not end an in-flight swipe.
        val previous = binding
        if (previous != null && previous.view === view && previous.owner === owner &&
            previous.width == (bitmap?.width ?: drawable.intrinsicWidth) &&
            previous.height == (bitmap?.height ?: drawable.intrinsicHeight)
        ) return previous.show(drawable)
        previous?.close()
        return Binding(view, drawable, owner).also {
            binding = it
            it.start()
        }.show(drawable)
    }

    private inner class Binding(
        val view: ImageView,
        private var image: Drawable,
        val owner: LifecycleOwner,
    ) : AutoCloseable, View.OnAttachStateChangeListener {
        private var bitmap = (image as? BitmapDrawable)?.bitmap
        val width = bitmap?.width ?: image.intrinsicWidth
        val height = bitmap?.height ?: image.intrinsicHeight
        private var generation = 0L
        private var waking = false
        private val inverse = Matrix()
        private val layoutChanged = View.OnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            // A drag started in the old coordinate space must not jump into the new one.
            if (l != oldL || t != oldT || r != oldR || b != oldB) cancel()
            updateEdges()
        }
        private val focus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (!focused) cancel()
            updateEdges()
        }
        private val lifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) cancel()
            if (event == Lifecycle.Event.ON_DESTROY) close()
        }

        fun show(next: Drawable): AutoCloseable {
            image = next
            bitmap = (next as? BitmapDrawable)?.bitmap
            val current = ++generation
            return AutoCloseable { if (generation == current) close() }
        }

        // Give only the upper edges of the visible Guest to its gestures.
        // The remaining sides and the bottom stay available to the host.
        private fun updateEdges() {
            val insets = view.rootWindowInsets?.getInsets(WindowInsets.Type.systemGestures())
            val drawable = view.drawable
            if (insets == null || drawable == null || !view.hasWindowFocus() || stopped) {
                view.systemGestureExclusionRects = emptyList()
                return
            }
            val content = RectF(drawable.bounds)
            view.imageMatrix.mapRect(content)
            content.offset(view.paddingLeft.toFloat(), view.paddingTop.toFloat())
            val top = kotlin.math.ceil(content.top).toInt().coerceAtLeast(0)
            val heightLimit = (view.resources.displayMetrics.density * 180).toInt()
            val bottom = minOf(view.height, content.centerY().toInt(), top + heightLimit)
            val left = kotlin.math.ceil(content.left).toInt().coerceAtLeast(0)
            val right = content.right.toInt().coerceAtMost(view.width)
            view.systemGestureExclusionRects = buildList {
                if (bottom <= top || right <= left) return@buildList
                if (insets.left > left) add(Rect(left, top, minOf(right, insets.left), bottom))
                val start = maxOf(left, view.width - insets.right)
                if (start < right) add(Rect(start, top, right, bottom))
            }
        }

        @SuppressLint("ClickableViewAccessibility") // A Guest touch surface, no host click action.
        fun start() {
            Log.i(TAG, "Touch surface bound to the current display")
            view.addOnAttachStateChangeListener(this)
            view.addOnLayoutChangeListener(layoutChanged)
            updateEdges()
            view.viewTreeObserver.addOnWindowFocusChangeListener(focus)
            view.setOnTouchListener { _, event -> handle(event) }
            owner.lifecycle.addObserver(lifecycle)
        }

        override fun onViewAttachedToWindow(v: View) = updateEdges()
        override fun onViewDetachedFromWindow(v: View) = close()

        @SuppressLint("ClickableViewAccessibility") // Only removes the Guest's gesture listener.
        override fun close() {
            if (binding !== this) return
            binding = null
            view.setOnTouchListener(null)
            view.removeOnAttachStateChangeListener(this)
            view.removeOnLayoutChangeListener(layoutChanged)
            view.systemGestureExclusionRects = emptyList()
            view.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(focus)
            owner.lifecycle.removeObserver(lifecycle)
            cancel()
        }

        private fun handle(event: MotionEvent): Boolean {
            val drawable = view.drawable ?: return cancel()
            val blocked = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
            if (binding !== this || stopped || drawable !== image || bitmap?.isRecycled == true ||
                (drawable as? BitmapDrawable)?.bitmap !== bitmap ||
                !view.isAttachedToWindow || !view.isShown || !view.hasWindowFocus() || view.alpha <= 0f ||
                !owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
                !event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || event.flags and blocked != 0 ||
                event.actionMasked == MotionEvent.ACTION_CANCEL || event.pointerCount !in 1..10 ||
                !view.imageMatrix.invert(inverse)
            ) return cancel()
            val bounds = drawable.bounds
            val points = List(event.pointerCount) { i ->
                val xy = floatArrayOf(event.getX(i) - view.paddingLeft, event.getY(i) - view.paddingTop)
                inverse.mapPoints(xy)
                val x = appOsInputAxis(xy[0], bounds.left, bounds.width()) ?: return cancel()
                val y = appOsInputAxis(xy[1], bounds.top, bounds.height()) ?: return cancel()
                Point(
                    event.getPointerId(i),
                    if (direct) x else screen.panelX(x, width, height),
                    if (direct) y else screen.panelY(y, width, height),
                    event.getPressure(i),
                )
            }
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                cancel()
                if (bitmap != null && bitmap === blackFrame) {
                    // Never toggle power or pass the wake gesture through to the lock screen.
                    waking = true
                    keyTap(runId, GuestKey.WAKEUP)
                    return true
                }
            } else if (waking) {
                if (action == MotionEvent.ACTION_UP) waking = false
                return true
            }
            if (action != MotionEvent.ACTION_DOWN && !motion.active) return false
            val batch = motion.encode(action, event.actionIndex, points) ?: return cancel()
            submit(batch, move = action == MotionEvent.ACTION_MOVE)
            if (action == MotionEvent.ACTION_DOWN) Log.d(TAG, "Guest touch started")
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_UP) {
                view.parent?.requestDisallowInterceptTouchEvent(motion.active && !stopped)
            }
            return true
        }

        private fun cancel(): Boolean {
            waking = false
            val release = motion.cancel() ?: return false
            view.parent?.requestDisallowInterceptTouchEvent(false)
            submit(release)
            return true
        }
    }
}
