// SPDX-License-Identifier: AGPL-3.0-only
// node scripts/userspace/system-server-deps.mjs STORE STAGED_ROOT NDK_LLVM_READELF [--surfaceflinger]
// Read-only checks of the pinned GSI against a pre-publish Guest tree.
// This is an ELF inventory, not a runtime linker or a system_server boot test.
import { deepStrictEqual, equal, ok } from 'node:assert/strict';
import { basename } from 'node:path';
import { openInventory, systemManifest } from './zygotedeps.mjs';

const display = process.argv.length === 6 && process.argv[5] === '--surfaceflinger';
if (process.argv.length !== 5 && !display) {
    throw new Error('Usage: node system-server-deps.mjs STORE STAGED_ROOT NDK_LLVM_READELF [--surfaceflinger]');
}
const { header, pinned, files, source, sha256, readBlob, needed, resolveLibrary, status } =
    openInventory(...process.argv.slice(2, 5));
const zygote = new Set([...systemManifest(source), ...systemManifest(source, 'ANGLE_LIBS'), 'libcompiler_rt.so']);
const server = new Set(systemManifest(source, 'SYSTEM_SERVER_LIBS'));
const rows = [];
function inspect(path, label, use) {
    const e = files.get(path);
    const apex = path.startsWith('/apex/');
    const executable = path === '/system/bin/surfaceflinger';
    const uid = apex ? 1000 : 0;
    ok(e && !e.l && !e.r, 'Missing regular file ' + path);
    deepStrictEqual([e.o, e.m, e.u, e.g, e.x?.['security.selinux']],
        [apex ? 'apex' : 'system', executable ? 0o755 : 0o644, uid, executable ? 2000 : uid,
            Buffer.from('u:object_r:' + label + ':s0\0').toString('base64')], path);
    const state = status(e, apex);
    rows.push({ e, state, use });
    return readBlob(e);
}

const root = display ? '/system/bin/surfaceflinger' : '/system/lib64/libandroid_servers.so';
const pending = new Map([[root, display ? 'init' : 'SystemServer.run']]);
const extra = [];
let exports = 0;
for (const [path, parent] of pending) {
    const data = inspect(path, display && path === root ? 'surfaceflinger_exec' : 'system_lib_file', parent);
    const deps = needed(data, path);
    if (path === root) equal(deps.length, display ? 50 : 107);
    if (path.startsWith('/apex/')) {
        // Never resolve a module's own dependencies using the platform map.
        rows.at(-1).state = 'apex-provider';
        exports++;
        continue;
    }
    const name = basename(path);
    if (zygote.has(name)) {
        rows.at(-1).state = 'zygote';
    } else if (display && server.has(name)) {
        rows.at(-1).state = 'system-server';
    } else if (!display || path !== root) {
        extra.push(name);
    }
    for (const dep of deps) {
        const target = resolveLibrary(dep);
        if (!pending.has(target)) pending.set(target, name);
    }
}
deepStrictEqual([pending.size - exports, exports], display ? [207, 6] : [311, 12]);
ok(source.includes('.chain(SYSTEM_SERVER_LIBS)'));

if (display) {
    deepStrictEqual(extra.sort(), systemManifest(source, 'SURFACEFLINGER_LIBS'));
    ok(source.includes('Stage::Graphics => SURFACEFLINGER_LIBS.as_slice()'));
    ok(source.includes('.chain(graphics)'));
    inspect('/system/etc/init/surfaceflinger.rc', 'system_file', 'init');
    for (const [key, entry, mode] of [
        ['SURFACEFLINGER', files.get(root), '0o555'],
        ['SURFACEFLINGER_RC', rows.at(-1).e, '0o400'],
    ]) {
        ok(source.includes(`const ${key}: &str = "${entry.p}";`), entry.p);
        const input = source.split(`path: ${key},`)[1]?.split('}')[0];
        ok(input?.includes(`sha256: "${entry.h}"`) && input.includes(`mode: ${mode},`) &&
            input.replaceAll('_', '').includes(`bytes: ${entry.s},`), entry.p);
    }
    console.error('SurfaceFlinger: executable, 206 platform DSOs, 6 APEX providers and init RC.');
    console.error('No dlopen, HAL availability, Binder, display or boot checks.');
} else {
    inspectServerConfig();
}

function inspectServerConfig() {
    deepStrictEqual(extra.sort(), [...server]);
    for (const jar of ['services.jar', 'com.android.location.provider.jar']) {
        const path = '/system/framework/' + jar;
        inspect(path, 'system_file', 'SYSTEMSERVERCLASSPATH');
        const { e } = rows.at(-1);
        const entry = source.split('"' + path + '"')[1]?.split(')')[0];
        ok(entry?.includes(e.h) && entry.replaceAll('_', '').includes(String(e.s)), path);
        rows.at(-1).state = 'framework';
    }

    const xml = [...files.values()].filter(e => /^\/system\/etc\/(permissions|sysconfig)\//.test(e.p));
    equal(xml.length, 28);
    for (const e of xml) {
        ok(e.p.endsWith('.xml'), e.p);
        inspect(e.p, 'system_file', 'SystemConfig');
    }
    const digest = sha256(xml.map(e => JSON.stringify(e) + '\n').join(''));
    equal(digest, source.match(/const SYSTEM_CONFIG_SHA256: &str =\s*"([a-f0-9]{64})";/)?.[1]);
    console.error('SystemServer: 311 platform DSOs, 12 APEX providers, 2 JARs and 28 SystemConfig XML files.');
}

const missing = rows.filter(row => row.state === 'missing');
const bytes = missing.reduce((sum, row) => sum + row.e.s, 0);
console.error('Android', header.build, 'AppOS index SHA-256', pinned);
console.error('New files relative to the base tree, Zygote' + (display ? ' and SystemServer:' : ':'),
    missing.length, 'bytes:', bytes);
console.log('state\tbytes\tfile\tuse\tsha256');
for (const { e, state, use } of rows) {
    console.log([state, e.s, e.p, use, e.h].join('\t'));
}
