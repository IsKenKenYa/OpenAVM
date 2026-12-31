//! Test only. Two child processes submit Binder UAPI memory images via their
//! own anonymous pipes. Only AppOS routes transactions and translates objects.
//! No system Binder devices, GSI processes or host service calls are involved.
#[cfg(unix)]
mod runner_probe;
use appos_binder::uapi::*;
use appos_binder::{
    BufferSpace, Caller, Driver, GuestFile, ManagerEvent, Opener, ProcId, Sleep, Waker,
};
use std::cell::RefCell;
use std::io::{Read, Write, stdin, stdout};
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};

type Result<T> = std::result::Result<T, Box<dyn std::error::Error>>;
const CLIENT_UID: u32 = 18001;
const MANAGER_UID: u32 = 18002;
const SERVICE: &str = "openavm.test.lookup";
// Android 14 / AppOS smwatch fixture, not the reordered Android 17 AIDL.
const CHECK_SERVICE: u32 = 2;
const ARG: usize = 8;
const COMMAND: usize = 64;
const READ: usize = 256;
const DATA: usize = 512;
const OFFSETS: usize = 896;
const PAGE: usize = 1024; // Only this many bytes are sent as ioctl input.
const AREA: usize = 16384;

fn check(ok: bool, message: &str) -> Result<()> {
    if ok { Ok(()) } else { Err(message.into()) }
}

// A snapshot of each child's receive mapping goes back with the ioctl result.
#[derive(Clone)]
struct Mapping(Arc<Mutex<Vec<u8>>>);
impl BufferSpace for Mapping {
    fn write(&mut self, off: usize, bytes: &[u8]) {
        if let Ok(mut map) = self.0.lock() {
            map[off..off + bytes.len()].copy_from_slice(bytes);
        }
    }
    fn clear(&mut self, off: usize, len: usize) {
        if let Ok(mut map) = self.0.lock() {
            map[off..off + len].fill(0);
        }
    }
}

struct User(u32);
impl Opener for User {
    fn euid(&self) -> u32 {
        self.0
    }
}

struct Wake(std::thread::Thread);
impl Waker for Wake {
    fn wake(&self) {
        self.0.unpark();
    }
}

struct Task {
    pid: i32,
    uid: u32,
    image: RefCell<[u8; PAGE]>,
}

impl Caller for Task {
    fn pid(&self) -> i32 {
        self.pid
    }
    fn tid(&self) -> i32 {
        self.pid
    }
    fn euid(&self) -> u32 {
        self.uid
    }
    fn read_mem(&self, addr: u64, dst: &mut [u8]) -> std::result::Result<(), i64> {
        let start = addr as usize;
        dst.copy_from_slice(
            self.image
                .borrow()
                .get(start..start.saturating_add(dst.len()))
                .ok_or(-14i64)?,
        );
        Ok(())
    }
    fn read_mem_short(&self, addr: u64, dst: &mut [u8]) -> usize {
        if self.read_mem(addr, dst).is_ok() {
            dst.len()
        } else {
            0
        }
    }
    fn write_mem(&self, addr: u64, src: &[u8]) -> std::result::Result<(), i64> {
        let start = addr as usize;
        self.image
            .borrow_mut()
            .get_mut(start..start.saturating_add(src.len()))
            .ok_or(-14i64)?
            .copy_from_slice(src);
        Ok(())
    }
    fn waker(&self) -> Arc<dyn Waker> {
        Arc::new(Wake(std::thread::current()))
    }
    fn sleep(&self) -> Sleep {
        Sleep::Interrupted
    }
    fn take_fd(&self, _: i32) -> std::result::Result<GuestFile, i64> {
        Err(-95)
    }
    fn install_fd(&self, _: &GuestFile) -> std::result::Result<i32, i64> {
        Err(-95)
    }
    fn close_fd(&self, _: i32) {}
}

struct Peer {
    driver: Arc<Driver>,
    proc: ProcId,
    task: Task,
    map: Mapping,
    child: Child,
}

#[cfg(any(unix, test))]
fn installed_probe(path: &str) -> bool {
    fn token(s: &str) -> bool {
        let value = s.strip_suffix("==").unwrap_or(s);
        value.len() == 22
            && value
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
    }
    let Some(parts) = path
        .strip_prefix("/data/app/~~")
        // AppOS Debug uses package-managed extracted libraries. Regular Debug
        // runs the same signed probe from the uncompressed APK entry.
        .and_then(|s| s.strip_suffix("/libopenavm_binder_probe.so"))
        .and_then(|s| {
            s.strip_suffix("/base.apk!/lib/arm64-v8a")
                .or_else(|| s.strip_suffix("/lib/arm64"))
        })
        .and_then(|s| s.split_once("/org.openavm-"))
    else {
        return false;
    };
    token(parts.0) && token(parts.1)
}

fn child_command() -> Result<Command> {
    #[cfg(target_os = "android")]
    {
        let path = std::env::args_os().next().ok_or("missing probe argv[0]")?;
        let path = path.to_str().ok_or("invalid probe path")?;
        if installed_probe(path) {
            let mut cmd = Command::new("/system/bin/linker64");
            cmd.arg(path);
            return Ok(cmd);
        }
        check(!path.contains('!'), "unexpected APK probe path")?;
    }
    let exe = std::env::current_exe()?;
    #[cfg(target_os = "android")]
    check(
        exe.file_name().is_none_or(|name| name != "linker64"),
        "unexpected direct linker invocation",
    )?;
    Ok(Command::new(exe))
}

#[test]
fn only_the_installed_debug_probe_is_accepted() {
    let apk = "/data/app/~~A123456789_b12345678-Z==/org.openavm-Abc1234567890123456789==/base.apk!/lib/arm64-v8a/libopenavm_binder_probe.so";
    assert!(installed_probe(apk));
    let extracted = apk.replace("base.apk!/lib/arm64-v8a", "lib/arm64");
    assert!(installed_probe(&extracted));
    for invalid in [
        "lib/arm",
        "lib/arm64-v8a",
        "lib/../lib/arm64",
        "files/lib/arm64",
    ] {
        assert!(!installed_probe(&extracted.replace("lib/arm64", invalid)));
    }
    for (old, new) in [
        ("org.openavm-", "org.openavm.fake-"),
        ("/data/app/", "/data/local/tmp/"),
        ("base.apk", "split.apk"),
        ("_probe.so", "_other.so"),
        ("arm64-v8a", "../arm64-v8a"),
        ("A1234", "/tmp/"),
    ] {
        assert!(!installed_probe(&apk.replace(old, new)));
        if extracted.contains(old) {
            assert!(!installed_probe(&extracted.replace(old, new)));
        }
    }
}

impl Peer {
    fn start(driver: &Arc<Driver>, node: usize, uid: u32, args: &[&str]) -> Result<Self> {
        let child = child_command()?
            .args(args)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()?;
        let task = Task {
            pid: child.id().try_into()?,
            uid,
            image: RefCell::new([0; PAGE]),
        };
        let proc = driver.open(node, &task, Arc::new(User(uid)), &[]);
        let map = Mapping(Arc::new(Mutex::new(vec![0; AREA])));
        let peer = Self {
            driver: driver.clone(),
            proc,
            task,
            map,
            child,
        };
        let len = driver
            .check_mmap(proc, &peer.task, AREA as u64, 1)
            .map_err(|e| format!("check_mmap {e}"))?;
        driver.map_area(proc, Box::new(peer.map.clone()), len);
        driver.area_mapped(proc, AREA as u64);
        Ok(peer)
    }

    // Transfer only memory snapshots. The pipe does not carry any routing,
    // service lookup, handle, sender identity or transaction decisions.
    fn step(&mut self, expected: u32) -> Result<()> {
        let image = self.task.image.get_mut();
        self.child
            .stdout
            .as_mut()
            .ok_or("no child stdout")?
            .read_exact(image)?;
        let cmd = u32_at(image, 0);
        check(cmd == expected, "unexpected child ioctl")?;
        let ret = self
            .driver
            .ioctl(self.proc, &self.task, cmd, ARG as u64, true)
            .ret;
        let image = self.task.image.get_mut();
        image[..8].copy_from_slice(&ret.to_le_bytes());
        let input = self.child.stdin.as_mut().ok_or("no child stdin")?;
        input.write_all(image)?;
        let map = self.map.0.lock().map_err(|_| "poisoned mapping")?;
        input.write_all(&map)?;
        Ok(())
    }
    fn finish(&mut self) -> Result<()> {
        drop(self.child.stdin.take());
        check(self.child.wait()?.success(), "child verification failed")
    }
}

impl Drop for Peer {
    fn drop(&mut self) {
        self.driver.release(self.proc);
        if !matches!(self.child.try_wait(), Ok(Some(_))) {
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

fn broker() -> Result<()> {
    let driver = Driver::new();
    let node = driver.add_device();
    driver.watch_manager(true);
    let mut client = Peer::start(&driver, node, CLIENT_UID, &["client"])?;
    let pid = client.task.pid;
    let mut manager = Peer::start(&driver, node, MANAGER_UID, &["manager", &pid.to_string()])?;
    check(
        manager.task.pid != pid,
        "the peers must be different processes",
    )?;
    manager.step(BINDER_SET_CONTEXT_MGR_EXT)?;
    manager.step(BINDER_WRITE_READ)?; // Enter the looper.
    client.step(BINDER_WRITE_READ)?; // Submit the synchronous request.
    manager.step(BINDER_WRITE_READ)?; // Receive the transaction.
    manager.step(BINDER_WRITE_READ)?; // Release the request and reply.
    client.step(BINDER_WRITE_READ)?; // Receive the translated handle.
    client.step(BINDER_WRITE_READ)?; // Release the reply.
    client.finish()?;
    manager.finish()?;
    let event = ManagerEvent {
        op: "checkService",
        name: SERVICE.into(),
        pid,
        status: 0,
        object: true,
    };
    check(
        driver.take_manager_events() == [event],
        "AppOS manager audit mismatch",
    )?;
    println!(
        "PASS private AppOS Binder probe: broker={} manager={} client={pid} checkService({SERVICE}) status=0 translated_handle=1",
        std::process::id(),
        manager.task.pid
    );
    Ok(())
}

// Child side. Addresses are offsets in this bounded test image, never pointers.
struct Image([u8; AREA * 2]);
impl Image {
    fn ioctl(&mut self, cmd: u32) -> Result<()> {
        self.0[..4].copy_from_slice(&cmd.to_le_bytes());
        let mut output = stdout().lock();
        output.write_all(&self.0[..PAGE])?;
        output.flush()?;
        let mut input = stdin().lock();
        input.read_exact(&mut self.0[..PAGE])?;
        input.read_exact(&mut self.0[AREA..])?;
        let ret = u64_at(&self.0, 0) as i64;
        if ret != 0 {
            return Err(format!("ioctl {cmd:#x} returned {ret}").into());
        }
        Ok(())
    }
    fn transfer(&mut self, commands: &[u8], receive: bool) -> Result<()> {
        let len = commands.len() as u64;
        let capacity = if receive { (DATA - READ) as u64 } else { 0 };
        let fields = [len, 0, COMMAND as u64, capacity, 0, READ as u64];
        for (chunk, word) in self.0[ARG..ARG + SIZE_BWR]
            .as_chunks_mut::<8>()
            .0
            .iter_mut()
            .zip(fields)
        {
            chunk.copy_from_slice(&word.to_le_bytes());
        }
        self.0[COMMAND..COMMAND + commands.len()].copy_from_slice(commands);
        self.ioctl(BINDER_WRITE_READ)?;
        check(
            u64_at(&self.0, ARG + 8) == len,
            "partially consumed Binder command",
        )
    }
    fn receive(&mut self, prefix: &[u32]) -> Result<TxnData> {
        self.transfer(&[], true)?;
        let size = prefix.len() * 4 + SIZE_TXN;
        check(
            u64_at(&self.0, ARG + 32) == size as u64,
            "unexpected response size",
        )?;
        for (i, cmd) in prefix.iter().enumerate() {
            check(
                u32_at(&self.0, READ + i * 4) == *cmd,
                "unexpected BR command",
            )?;
        }
        Ok(TxnData::decode(
            &self.0[READ + prefix.len() * 4..READ + size],
        ))
    }
    fn mapped(&self, offset: u64, len: u64) -> Result<&[u8]> {
        let start = usize::try_from(offset)?;
        let end = start
            .checked_add(usize::try_from(len)?)
            .ok_or("address overflow")?;
        check(start >= AREA, "transaction outside receive mapping")?;
        self.0
            .get(start..end)
            .ok_or_else(|| "invalid mapped range".into())
    }
}

fn request() -> Vec<u8> {
    // System Parcel interface token, followed by the requested String16.
    let mut parcel = Vec::new();
    for word in [0x8000_0000u32, u32::MAX, 0x5359_5354] {
        parcel.extend_from_slice(&word.to_le_bytes());
    }
    for name in ["android.os.IServiceManager", SERVICE] {
        parcel.extend_from_slice(&(name.encode_utf16().count() as i32).to_le_bytes());
        for unit in name.encode_utf16().chain([0]) {
            parcel.extend_from_slice(&unit.to_le_bytes());
        }
        parcel.resize(parcel.len().next_multiple_of(4), 0);
    }
    parcel
}

fn manager(pid: i32) -> Result<()> {
    let mut mem = Image([0; AREA * 2]);
    mem.ioctl(BINDER_SET_CONTEXT_MGR_EXT)?;
    mem.transfer(&BC_ENTER_LOOPER.to_le_bytes(), false)?;
    let tx = mem.receive(&[BR_NOOP, BR_TRANSACTION])?;
    check(
        tx.target == 0
            && tx.code == CHECK_SERVICE
            && tx.sender_pid == pid
            && tx.sender_euid == CLIENT_UID
            && tx.offsets_size == 0,
        "invalid request metadata",
    )?;
    check(
        mem.mapped(tx.buffer, tx.data_size)? == request(),
        "invalid IServiceManager request",
    )?;

    // EX_NONE, local flat_binder_object, stability. AppOS must translate the
    // local object to a handle before it reaches the other process.
    mem.0[DATA + 4..DATA + 8].copy_from_slice(&BINDER_TYPE_BINDER.to_le_bytes());
    mem.0[DATA + 12..DATA + 20].copy_from_slice(&0x1a00u64.to_le_bytes());
    mem.0[DATA + 20..DATA + 28].copy_from_slice(&0x1b00u64.to_le_bytes());
    mem.0[OFFSETS..OFFSETS + 8].copy_from_slice(&4u64.to_le_bytes());
    let reply = TxnData {
        buffer: DATA as u64,
        data_size: (SIZE_FLAT + 8) as u64,
        offsets: OFFSETS as u64,
        offsets_size: 8,
        ..TxnData::default()
    };
    let mut cmd = BC_FREE_BUFFER.to_le_bytes().to_vec();
    cmd.extend_from_slice(&tx.buffer.to_le_bytes());
    cmd.extend_from_slice(&BC_REPLY.to_le_bytes());
    cmd.extend_from_slice(&reply.encode());
    mem.transfer(&cmd, false)?;
    check(stdin().read(&mut [0])? == 0, "unexpected pipe data")
}

fn client() -> Result<()> {
    let mut mem = Image([0; AREA * 2]);
    let parcel = request();
    mem.0[DATA..DATA + parcel.len()].copy_from_slice(&parcel);
    let txn = TxnData {
        code: CHECK_SERVICE,
        flags: TF_ACCEPT_FDS,
        buffer: DATA as u64,
        data_size: parcel.len() as u64,
        ..TxnData::default()
    };
    let mut cmd = BC_TRANSACTION.to_le_bytes().to_vec();
    cmd.extend_from_slice(&txn.encode());
    mem.transfer(&cmd, false)?;
    let tx = mem.receive(&[BR_NOOP, BR_TRANSACTION_COMPLETE, BR_REPLY])?;
    check(
        tx.sender_pid == 0
            && tx.sender_euid == MANAGER_UID
            && tx.offsets_size == 8
            && tx.data_size == (SIZE_FLAT + 8) as u64,
        "invalid reply metadata",
    )?;
    let reply = mem.mapped(tx.buffer, tx.data_size)?;
    check(
        u64_at(mem.mapped(tx.offsets, 8)?, 0) == 4
            && u32_at(reply, 0) == 0
            && u32_at(reply, 4) == BINDER_TYPE_HANDLE
            && u64_at(reply, 12) == 1
            && u64_at(reply, 20) == 0,
        "missing translated Binder handle",
    )?;
    let mut free = BC_FREE_BUFFER.to_le_bytes().to_vec();
    free.extend_from_slice(&tx.buffer.to_le_bytes());
    mem.transfer(&free, false)
}

fn main() -> Result<()> {
    let mut args = std::env::args().skip(1);
    match args.next().as_deref() {
        None => broker(),
        #[cfg(unix)]
        Some("runners") => runner_probe::run(false),
        #[cfg(any(target_os = "android", target_os = "linux"))]
        Some("graphics") if args.next().is_none() => runner_probe::run(true),
        Some("client") => client(),
        Some("manager") => manager(args.next().ok_or("expected caller PID")?.parse()?),
        _ => Err("run the probe without arguments".into()),
    }
}
