// SPDX-License-Identifier: AGPL-3.0-only
// node scripts/userspace/volddeps.mjs STORE STAGED_ROOT NDK_LLVM_READELF
// Requires the base Guest tree with framework VINTF, before AppOS publish.
// Read-only. No service or Guest binary is staged or executed.
import { deepStrictEqual, equal, ok } from 'node:assert/strict';
import { basename } from 'node:path';
import { openInventory, systemManifest } from './zygotedeps.mjs';

if (process.argv.length !== 5) throw new Error('Usage: node volddeps.mjs STORE STAGED_ROOT NDK_LLVM_READELF');
const [store, root, readelf] = process.argv.slice(2);
const { header, pinned, files, source, sha256, readBlob, needed, resolveLibrary, status } =
    openInventory(store, root, readelf);
const planned = new Set([...systemManifest(source), ...systemManifest(source, 'ANGLE_LIBS')]);
const rows = new Map();
function inspect(path, label, group = 0) {
    if (rows.has(path)) return rows.get(path);
    const e = files.get(path);
    const apex = path.startsWith('/apex/');
    const binary = path.startsWith('/system/bin/');
    ok(e && !e.l && !e.r, 'Missing regular file ' + path);
    deepStrictEqual([e.o, e.m, e.u, e.g, e.x?.['security.selinux']],
        [apex ? 'apex' : 'system', binary ? 0o755 : 0o644, apex ? 1000 : 0, apex ? 1000 : group,
            Buffer.from('u:object_r:' + label + ':s0\0').toString('base64')], path);
    let state = status(e, apex);
    if (state === 'missing' && path.startsWith('/system/lib64/') && planned.has(basename(path))) {
        state = 'planned-platform';
    }
    const data = readBlob(e);
    const result = { e, data, state, label };
    rows.set(path, result);
    return result;
}

function config(name, label = 'system_file', expected = 'staged') {
    const row = inspect('/system/etc/' + name, label);
    equal(row.state, expected, 'Wrong baseline for ' + name);
    return row.data.toString();
}

const init = config('init/hw/init.rc');
const service = config('init/vold.rc', 'system_file', 'missing');
let action;
const commands = [];
for (const line of init.split('\n')) {
    const command = line.split('#')[0].trim();
    if (command.startsWith('on ')) action = command.slice(3);
    if (command === 'start vold' || command.includes('/system/bin/vdc ')) commands.push([action, command]);
}
const invoke = 'exec - system system -- /system/bin/vdc ';
deepStrictEqual(commands, [
    ['early-fs', 'start vold'],
    ['post-fs', invoke + 'checkpoint markBootAttempt'],
    ['post-fs-data', invoke + 'checkpoint prepareCheckpoint'],
    ['post-fs-data', invoke + 'keymaster earlyBootEnded'],
]);
const directives = new Set(service.replace(/\\\n/g, ' ').trim().split('\n').map(line => line.trim().replace(/\s+/g, ' ')));
const serviceArgs = ['service vold /system/bin/vold'];
for (const name of ['blkid', 'blkid_untrusted', 'fsck', 'fsck_untrusted']) {
    serviceArgs.push('--' + name + '_context=u:r:' + name + ':s0');
}
for (const expected of [serviceArgs.join(' '), 'class core', 'group root reserved_disk', 'user root',
    'shutdown critical', 'reboot_on_failure reboot,vold-failed']) ok(directives.has(expected), expected);

const manifest = config('vintf/manifest/android.system.vold-service.xml');
ok(manifest.includes('<name>android.system.vold</name>') && manifest.includes('<fqname>IVold/default</fqname>'));
function contexts(kind, labels) {
    const lines = config('selinux/plat_' + kind + '_contexts', kind + '_contexts_file')
        .split('\n').map(line => line.trim().split(/\s+/));
    for (const [pattern, label] of labels) {
        deepStrictEqual(lines.filter(parts => parts[0] === pattern).map(parts => parts[1]),
            ['u:object_r:' + label + ':s0'], pattern);
    }
}
contexts('file', [['/system/bin/vdc', 'vdc_exec'], ['/system/bin/vold', 'vold_exec'],
    ['/metadata/vold(/.*)?', 'vold_metadata_file'], ['/data/misc/vold(/.*)?', 'vold_data_file']]);
contexts('service', [['vold', 'vold_service'], ['android.system.vold.IVold/default', 'fwk_vold_service'],
    ['android.security.maintenance', 'keystore_maintenance_service']]);
contexts('property', [['vold.', 'vold_prop'], ['keystore.boot_level', 'keystore_listen_prop'],
    ['sys.powerctl', 'powerctl_prop']]);
// Check the pinned source declarations. Effective decisions still require
// the compiled policy and a separate check of allowed Binder methods.
const cil = new Set(config('selinux/plat_sepolicy.cil', 'sepolicy_file').split('\n'));
for (const rule of [
    'typetransition init vdc_exec process vdc', 'typetransition init vold_exec process vold',
    'allow vdc vold_service (service_manager (find))', 'allow vdc vold (binder (call transfer))',
    'allow vold vdc (binder (transfer))', 'allow vold vold_service (service_manager (add find))',
    'allow vold fwk_vold_service (service_manager (add find))',
    'allow vold keystore_maintenance_service (service_manager (find))',
    'allow vold keystore (binder (call))', 'allow keystore vold (binder (transfer))',
    'allow vold keystore (keystore2 (early_boot_ended))', 'allow vold keystore (keystore2 (delete_all_keys))',
]) ok(cil.has('(' + rule + ')'), rule);

const uses = new Map();
for (const [name, directCount, total] of [['vdc', 10, 14], ['vold', 29, 42]]) {
    const program = '/system/bin/' + name;
    const closure = new Map([[program, 'program']]);
    for (const [path, role] of closure) {
        const row = path === program ? inspect(path, name + '_exec', 2000) : inspect(path, 'system_lib_file');
        if (path === program) equal(row.state, 'missing', 'Unexpected executable in Guest tree');
        // Only the four Bionic DSOs are involved here. A different APEX
        // provider would need an independent check of its linker namespace.
        if (path.startsWith('/apex/')) {
            ok(path.startsWith('/apex/com.android.runtime@1/lib64/bionic/'), path);
            ok(row.state !== 'missing', path);
        }
        if (!uses.has(path)) uses.set(path, []);
        uses.get(path).push(name + ':' + role);
        row.deps ??= needed(row.data, path);
        if (path === program) equal(row.deps.length, directCount);
        for (const dep of row.deps) {
            const target = resolveLibrary(dep);
            if (!closure.has(target)) closure.set(target, path === program ? 'direct' : 'transitive');
        }
    }
    equal(closure.size, total, name);
}
const additional = [...rows.values()].filter(({ e, state }) => e.p.startsWith('/system/lib64/') && state === 'missing');
deepStrictEqual(additional.map(({ e }) => basename(e.p)).sort(), systemManifest(source, 'VOLD_EXTRA_LIBS'));

console.log('Android', header.build, 'AppOS index SHA-256', pinned);
console.log('Baseline:', root, 'appos-apex-stage.rs SHA-256', sha256(source));
console.log('Verified', rows.size, 'files including', uses.size, 'ELFs. Additional platform libraries:',
    additional.length, 'bytes:', additional.reduce((sum, row) => sum + row.e.s, 0));
console.log('Offline checks only. No default fstab, device, power, Binder method or boot validation.');
console.log('state\tbytes\tfile\tselinux-type\tuse\tsha256');
for (const [path, { e, state, label }] of rows) {
    console.log([state, e.s, path, label, uses.get(path)?.join(',') ?? 'configuration', e.h].join('\t'));
}
