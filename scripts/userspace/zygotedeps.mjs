// SPDX-License-Identifier: AGPL-3.0-only
// node scripts/userspace/zygotedeps.mjs STORE STAGED_ROOT NDK_LLVM_READELF
// node scripts/userspace/zygotedeps.mjs STORE STAGED_ROOT --class-id 7df78cb1
// Read only. Feed verified blob bytes to the NDK, never execute a Guest binary.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, statSync } from 'node:fs';
import { basename, join } from 'node:path';
import { pathToFileURL } from 'node:url';

// Both CLI tools use the same pinned AppOS export. Keep APEX providers
// module-qualified and only inspect original bytes, never execute them.
export function openInventory(store, root, readelf) {
    const sha256 = data => createHash('sha256').update(data).digest('hex');
    const index = readFileSync(join(store, 'index.jsonl'));
    // Same deterministic AppOS export as scripts/userspace/appos-gsi.rs.
    const pinned = '675eabd84f5f8273fa853dac560de5867b30f9b03b62a121edf95591e7e43e27';
    if (sha256(index) !== pinned) throw new Error('Unrecognized AppOS index.jsonl');
    const [header, ...entries] = index.toString().trimEnd().split('\n').map(line => JSON.parse(line));
    const files = new Map(entries.filter(e => e.t === 'f').map(e => [e.p, e]));
    const apex = entries.filter(e => e.t === 'f' && /^\/apex\/[^/]+\/lib64\/(?:bionic\/)?[^/]+\.so$/.test(e.p));
    if (!statSync(join(root, 'system/lib64')).isDirectory() || !existsSync(join(root, 'system/bin/init'))) {
        throw new Error('Expected a prepared Guest root');
    }

    // Keep the existing OD_LIBS inventory module-qualified. An ART-local libbase
    // cannot satisfy a platform libbase dependency just because its name matches.
    const source = readFileSync(new URL('./appos-apex-stage.rs', import.meta.url), 'utf8');
    const plan = source.match(/const OD_LIBS:.*? = &\[([\s\S]+?)\r?\n\];/);
    if (!plan) throw new Error('Missing OD_LIBS');
    const planned = new Set();
    const groups = /\(\s*"([^"]+)",\s*"[^"]+",\s*&\[([^\]]+)\],\s*\)/g;
    if (plan[1].replace(groups, '').replace(/[\s,]/g, '')) throw new Error('Unrecognized OD_LIBS layout');
    for (const [, dir, names] of plan[1].matchAll(groups)) {
        const library = /"([^"/]+\.so)"/g;
        if (names.replace(library, '').replace(/[\s,]/g, '')) throw new Error('Unexpected OD_LIBS name');
        for (const [, name] of names.matchAll(library)) {
            const path = dir + '/' + name;
            if (!files.has(path)) throw new Error('Unknown OD_LIBS path: ' + path);
            planned.add(path);
        }
    }

    function readBlob(entry) {
        const data = readFileSync(join(store, 'blobs', entry.h.slice(0, 2), entry.h));
        if (data.length !== entry.s || sha256(data) !== entry.h) throw new Error('Blob mismatch: ' + entry.p);
        return data;
    }

    function needed(data, path) {
        const elf = execFileSync(readelf, ['-W', '-h', '-d', '-'], {
            input: data, encoding: 'utf8', windowsHide: true,
        });
        if (!/Class:\s+ELF64/.test(elf) || !/Machine:\s+AArch64/.test(elf) || !elf.includes('Dynamic section')) {
            throw new Error('Unexpected ELF: ' + path);
        }
        return elf.split('\n').filter(line => line.includes('(NEEDED)')).map(line => {
            const match = line.match(/\[([^\]/]+\.so)\]\s*$/);
            if (!match) throw new Error('Unexpected DT_NEEDED: ' + line);
            return match[1];
        });
    }

    function resolveLibrary(name) {
        const platform = '/system/lib64/' + name;
        if (files.has(platform)) return platform;
        const candidates = apex.filter(e => basename(e.p) === name);
        if (candidates.length !== 1) throw new Error('Missing or ambiguous APEX provider: ' + name);
        return candidates[0].p;
    }

    function status(entry, isApex) {
        const relative = isApex
            ? entry.p.replace(/^\/apex\/([^@]+)@\d+\//, (_, module) =>
                'openavm-runtime-payload/' + (module === 'com.android.runtime' ? 'content' : module) + '/')
            : entry.p.slice(1);
        const staged = join(root, relative);
        if (existsSync(staged)) {
            if (sha256(readFileSync(staged)) !== entry.h) throw new Error('Staged digest mismatch: ' + entry.p);
            return 'staged';
        }
        return planned.has(entry.p) ? 'planned-od' : 'missing';
    }

    return { header, pinned, files, source, sha256, readBlob, needed, resolveLibrary, status };
}

export function systemManifest(source, name = 'ZYGOTE_LIBS') {
    if (!/^[A-Z_]+$/.test(name)) throw new Error('Invalid list name');
    const manifest = source.match(new RegExp('const ' + name + String.raw`: &\[&str; (\d+)\] = &\[([\s\S]+?)\r?\n\];`));
    const expected = manifest?.[2].match(/"[^"]+"/g)?.map(name => JSON.parse(name));
    if (!expected || Number(manifest[1]) !== expected.length || expected.length !== new Set(expected).size) {
        throw new Error('Invalid ' + name + ' manifest');
    }
    return expected;
}

// Same diagnostic identifier as guest-zygote-java.h. Only accept a unique
// match from the verified image. Never use this to authorize a file or UID.
export function lookupPreloadClass(lines, id) {
    if (!/^[a-f0-9]{8}$/.test(id) || id === '00000000') throw new Error('Invalid class ID');
    const matches = [];
    for (const [index, line] of lines.entries()) {
        const name = line.trim();
        if (name.length > 255) continue;
        if (!/^[a-zA-Z_$][a-zA-Z_$0-9]*(?:\.[a-zA-Z_$][a-zA-Z_$0-9]*)+$/.test(name)) continue;
        let hash = 2166136261;
        for (const byte of Buffer.from(name)) hash = Math.imul(hash ^ byte, 16777619) >>> 0;
        if (hash.toString(16).padStart(8, '0') === id) matches.push({ line: index + 1, name });
    }
    if (matches.length !== 1) throw new Error('Expected a unique class, found ' + matches.length);
    return matches[0];
}

const cli = process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href;
if (cli && process.argv[4] === '--class-id' && process.argv.length === 6) {
    const { files, readBlob } = openInventory(process.argv[2], process.argv[3]);
    const lines = readBlob(files.get('/system/etc/preloaded-classes')).toString().split(/\r?\n/);
    console.log(JSON.stringify(lookupPreloadClass(lines, process.argv[5])));
} else if (cli) {
    const [store, root, readelf] = process.argv.slice(2);
    if (process.argv.length !== 5) {
        throw new Error('Usage: node zygotedeps.mjs STORE STAGED_ROOT NDK_LLVM_READELF');
    }
    const { header, pinned, files, source, sha256, readBlob, needed, resolveLibrary, status } =
        openInventory(store, root, readelf);
    // As in stage.rs, follow the system DT_NEEDED worklist once per library.
    // Stop at APEX exports rather than guessing private linker namespaces.
    const program = '/system/bin/app_process64';
    const pending = new Map([[program, '-']]);
    // ART's InitializeNativeLoader loads these via OpenSystemLibrary before
    // Java startup. DT_NEEDED on app_process64 alone cannot discover them.
    const config = files.get('/system/etc/public.libraries.txt');
    if (!config || status(config, false) !== 'staged') throw new Error('Missing verified public library list');
    const preload = new Set();
    for (const line of readBlob(config).toString().split('\n')) {
        const text = line.split('#')[0].trim();
        if (!text) continue;
        const [name, ...flags] = text.split(/\s+/);
        if (!/^[a-zA-Z0-9_+.-]+\.so$/.test(name) || flags.some(f => !['32', '64', 'nopreload'].includes(f)) ||
            new Set(flags).size !== flags.length || (flags.includes('32') && flags.includes('64'))) {
            throw new Error('Unexpected public library: ' + text);
        }
        if (flags.includes('nopreload') || flags.includes('32')) continue;
        if (preload.has(name)) throw new Error('Duplicate preload: ' + name);
        preload.add(name);
        pending.set(resolveLibrary(name), basename(config.p));
    }
    // EGL's system driver lookup runs after the public wrapper is loaded.
    const drivers = systemManifest(source, 'ANGLE_LIBS');
    const required = ['libEGL_angle.so', 'libGLESv1_CM_angle.so', 'libGLESv2_angle.so'];
    if (JSON.stringify(drivers) !== JSON.stringify(required)) throw new Error('Invalid system ANGLE set');
    for (const driver of drivers) {
        const target = '/system/lib64/' + driver;
        if (!files.has(target) || pending.has(target)) throw new Error('Unexpected ANGLE input: ' + target);
        pending.set(target, 'ro.hardware.egl=angle');
    }
    if (!source.includes('.chain(["libcompiler_rt.so"].iter())')) {
        throw new Error('Missing Zygote compiler runtime');
    }
    pending.set('/system/lib64/libcompiler_rt.so', 'ZygoteInit.preloadSharedLibraries');
    // Static initializers of preloaded Java classes can load private JNI
    // libraries which are absent from the public native library list.
    const classes = readBlob(files.get('/system/etc/preloaded-classes')).toString().split(/\r?\n/);
    const classLibraries = new Map([
        ['com.android.internal.dev.perfetto.sdk.PerfettoTrack', 'libperfetto_framework_jni.so'],
        ['android.media.CamcorderProfile', 'libmedia_jni.so'],
        ['android.media.SoundPool', 'libsoundpool.so'],
        ['android.media.audiofx.AudioEffect', 'libaudioeffect_jni.so'],
        ['android.renderscript.RenderScript', 'librs_jni.so'],
        ['android.webkit.WebViewLibraryLoader', 'libwebviewchromium_loader.so'],
        ['android.drm.DrmManagerClient', 'libdrmframework_jni.so'],
        ['android.os.VintfObject', 'libvintf_jni.so'],
        ['android.net.rtp.RtpStream', 'librtp_jni.so'],
    ]);
    for (const [name, library] of classLibraries) {
        if (!classes.includes(name)) throw new Error('Unexpected preloaded class: ' + name);
        const target = '/system/lib64/' + library;
        if (!files.has(target)) throw new Error('Missing JNI library: ' + library);
        pending.set(target, name);
    }
    const rows = [];
    for (const [path, parent] of pending) {
        const entry = files.get(path);
        const data = readBlob(entry);
        const isApex = path.startsWith('/apex/');
        rows.push({ ...entry, isApex, parent, state: status(entry, isApex) });
        if (isApex) continue;
        for (const name of needed(data, path)) {
            const target = resolveLibrary(name);
            if (!pending.has(target)) pending.set(target, basename(path));
        }
    }

    const system = rows.filter(e => !e.isApex);
    const exports = rows.filter(e => e.isApex);
    const names = system.slice(1).map(e => basename(e.p)).sort();
    const expected = systemManifest(source).concat(drivers, 'libcompiler_rt.so').sort();
    if (JSON.stringify(names) !== JSON.stringify(expected)) {
        throw new Error('ZYGOTE_LIBS differs from the platform and preload closure. Missing: ' +
            names.filter(n => !expected.includes(n)).join(', ') + '. Extra: ' +
            expected.filter(n => !names.includes(n)).join(', '));
    }
    const app = source.match(/BootInput \{\s*path: APP_PROCESS64,([^}]+)\}/)?.[1];
    if (!source.includes('const APP_PROCESS64: &str = "' + program + '";') ||
        !app?.includes('sha256: "' + system[0].h + '"') || !app.includes('mode: 0o500,')) {
        throw new Error('Unexpected app_process64 staging policy');
    }
    // stage.rs copies this upstream service definition before the AppOS step.
    // A partial export can contain only the binary and libraries under test.
    const rc = files.get('/system/etc/init/hw/init.zygote64.rc');
    const rcDigest = status(rc, false) === 'staged' ? rc.h : 'not checked (absent from baseline)';
    const missing = system.filter(e => e.state === 'missing');
    const direct = missing.filter(e => e.parent === basename(program));
    for (const e of missing) e.state = 'planned-zygote';
    const version = execFileSync(readelf, ['--version'], { encoding: 'utf8', windowsHide: true });
    console.log('Android', header.build, 'AppOS index SHA-256', pinned);
    console.log('Reproduce: node scripts/userspace/zygotedeps.mjs', JSON.stringify(store), JSON.stringify(root), 'NDK_LLVM_READELF');
    console.log('Baseline:', root, '+ OD_LIBS from scripts/userspace/appos-apex-stage.rs (SHA-256 ' + sha256(source) + ')');
    console.log('Reader:', version.trim().replace(/\s+/g, ' '));
    console.log('Verified blobs:', rows.length, 'Program: 1 System DSOs:', system.length - 1, 'APEX exports:', exports.length);
    console.log('Program:', system[0].state, 'System DSOs added for Zygote:', missing.filter(e => e.p !== program).length,
        'Original init.zygote64.rc SHA-256:', rcDigest);
    console.log('Additional platform bytes including program:', missing.reduce((sum, e) => sum + e.s, 0));
    console.log('Direct additional system DSOs:', direct.map(e => basename(e.p)).join(', ') || 'none');
    console.log('Offline only. staged = baseline file, planned-od = OD_LIBS, planned-zygote = app_process64 (0500) and system DSOs (0400).');
    console.log('Public preloads:', preload.size, 'APEX candidates are digest-checked leaves. No APEX-internal traversal, dlopen, namespace or boot verification.');
    console.log('state\tbytes\tfile\tfirst-needed-by\tsha256');
    for (const e of rows) console.log([e.state, e.s, e.p, e.parent, e.h].join('\t'));
}
