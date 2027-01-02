#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Exercise egl-stage.py against the same local assets used by the Debug build."""
import gzip
import hashlib
import importlib.util
import re
import runpy
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location("egl_stage", HERE / "egl-stage.py")
egl = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(egl)


class StageTests(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.prop = self.root / "build.prop"
        self.original = (HERE / "build.prop").read_bytes().replace(b"\r", b"")
        self.prop.write_bytes(self.original)

    def test_media_profiles_and_license_are_staged_together(self):
        stage_media = runpy.run_path(str(HERE / "stage-vendor.py"))["stage_media"]
        (self.root / "etc").mkdir()
        notices = self.root / "notices"
        notices.mkdir()
        stage_media(self.root, notices)
        profiles = self.root / "etc/media_profiles_V1_0.xml"
        self.assertEqual(profiles.read_bytes(), (HERE / profiles.name).read_bytes())
        config = ET.parse(profiles).getroot()
        self.assertEqual(config.tag, "MediaSettings")
        self.assertTrue(config.findall("CamcorderProfiles"))
        self.assertTrue(config.findall("VideoEncoderCap"))
        notice = (notices / "goldfish-media-Apache-2.0.txt").read_bytes()
        self.assertIn(b"Android Open Source Project", notice)
        self.assertIn(b"Apache License", notice)
        with self.assertRaises(FileExistsError):
            stage_media(self.root, notices)

    def test_optional_provider_policy_matches_the_compiled_input(self):
        stage = runpy.run_path(str(HERE / "stage-vendor.py"))["stage_components"]
        (self.root / "etc").mkdir()
        stage(self.root)
        cil = (self.root / "optional.cil").read_bytes()
        self.assertEqual(hashlib.sha256(cil).hexdigest(),
                         "fe93095e9dfeea36882093db738d853f93922823f79f1612af881e5f433f0aea")
        self.assertNotIn(b"untrusted_app", cil)
        self.assertNotIn(b"permissive", cil)
        self.assertFalse((self.root / "mtdstub").exists())

    def test_framework_component_defaults_only_target_missing_vendor_hardware(self):
        stage = runpy.run_path(str(HERE / "stage-vendor.py"))["stage_components"]
        (self.root / "etc").mkdir()
        stage(self.root)
        config = ET.parse(self.root / "etc/openavm-components.xml").getroot()
        self.assertEqual(config.tag, "permissions")
        expected = {
            "com.qualcomm.qcrilmsgtunnel": 2,
            "org.codeaurora.ims": 2,
            "com.qualcomm.location": 4,
        }
        self.assertEqual(len(config), len(expected))
        for package in config:
            self.assertEqual(package.tag, "component-override")
            self.assertEqual(len(package), expected[package.attrib["package"]])
            self.assertEqual(len(package), len({c.attrib["class"] for c in package}))
            for component in package:
                self.assertEqual(component.tag, "component")
                self.assertTrue(component.attrib["class"].startswith("."))
                self.assertEqual(component.attrib["enabled"], "false")
        with self.assertRaises(FileExistsError):
            stage(self.root)

    def test_exact_driver_set_and_no_overwrite(self):
        egl.stage(self.root)
        self.assertEqual(self.prop.read_bytes(), self.original + b"ro.hardware.vulkan=pastel\n")
        self.assertEqual({p.name for p in (self.root / "egl").iterdir()}, set(egl.LIBS))
        gralloc = self.root / "gralloc"
        self.assertEqual(len(list(gralloc.iterdir())), 17)
        self.assertTrue((gralloc / "mapper.minigbm.so").is_file())
        self.assertTrue((gralloc / "android.hardware.graphics.allocator-service.minigbm").is_file())
        self.assertFalse((gralloc / "android.hardware.graphics.allocator-V2-ndk.so").exists())
        config = gzip.decompress((self.root / "v2417a.config.gz").read_bytes())
        self.assertEqual(config.splitlines(), [b"CONFIG_ARM64_4K_PAGES=y", b"CONFIG_VMAP_STACK=y"])

    def test_goldfish_is_a_separate_gles_profile(self):
        egl.stage(self.root)
        props = (self.root / "goldfish.prop").read_bytes().splitlines()
        self.assertIn(b"ro.hardware.gralloc=ranchu", props)
        self.assertIn(b"ro.hardware.egl=emulation", props)
        self.assertFalse(any(b"pastel" in p or b"angle" in p for p in props))
        pins = (self.root / "goldfish_pins.rs").read_text(encoding="ascii")
        self.assertIn("FRAMEWORK_GRALLOC: Option<(&[u8], &[u8])> = None;", pins)
        self.assertIn("ASG_VULKAN: Option<&[u8]> = None;", pins)
        self.assertFalse((self.root / "mesa.ranchu").exists())
        self.assertFalse((self.root / "allocator.ranchu").exists())
        self.assertFalse((self.root / "mapper.ranchu.so").exists())
        base, candidate = pins.split("const GOLDFISH_VULKAN_PINS: Pins = &[\n")
        candidate, radios = candidate.split("const GOLDFISH_RADIO_PINS: Pins = &[\n")
        self.assertEqual(base.count('    ("'), 47)
        self.assertEqual(candidate.count('    ("'), 50)
        self.assertEqual(radios.count('    ("'), 16)
        self.assertNotIn('android.hardware.wifi-service', base + candidate)
        self.assertNotIn('vulkan.ranchu.so', radios)
        self.assertNotIn("vulkan.ranchu.so", base)
        self.assertIn("vulkan.ranchu.so", candidate)
        self.assertNotIn(b"ro.hardware.vulkan=ranchu", props)
        self.assertFalse((self.root / "lib64/hw/vulkan.ranchu.so").exists())
        self.assertIn('mapper.ranchu.so', pins)
        self.assertNotIn('minigbm.so', pins.replace('libminigbm.so', ''))
        rc = (self.root / "goldfish.rc").read_text(encoding="utf-8")
        self.assertNotIn('screenrecord', rc)
        base_rc, vulkan_rc = rc.split("on early-init && property:ro.hardware.vulkan=ranchu\n")
        self.assertIn("setprop debug.hwui.renderer skiagl\n", base_rc)
        self.assertIn("setprop debug.renderengine.backend skiaglthreaded\n", base_rc)
        self.assertNotIn("skiavk", base_rc)
        self.assertIn("    setprop debug.hwui.renderer skiavk\n", vulkan_rc)
        self.assertIn("    setprop debug.renderengine.backend skiavkthreaded\n", vulkan_rc)
        with self.assertRaises(ValueError):
            egl.stage(self.root)

    def test_vulkan_candidate_does_not_change_the_desktop_cache(self):
        goldfish = runpy.run_path(str(HERE / "goldfish-stage.py"))
        read = goldfish["manifest"]
        base = read("goldfish-17096306.txt", goldfish["PINS"])
        extra = read("goldfish-vulkan-17096306.txt", goldfish["VK_PINS"])
        names = {line.split()[-1] for line in extra.decode("ascii").splitlines()}
        self.assertEqual(names, {"vulkan.ranchu.so", "libz.so", "libzstd.so"})
        self.assertTrue(names.isdisjoint(base.decode("ascii").split()))
        default = goldfish["pinned_files"]()
        candidate = goldfish["pinned_files"](vulkan=True)
        self.assertEqual(set(candidate) - set(default), names)
        self.assertTrue(default.items() <= candidate.items())
        self.assertEqual(goldfish["source"]("vulkan.ranchu.so"), "lib64/hw/vulkan.ranchu.so")
        with self.assertRaisesRegex(ValueError, "manifest"):
            read("goldfish-vulkan-17096306.txt", goldfish["PINS"])

    def test_ranchu_requires_a_complete_compatible_pair(self):
        root = self.root / "out"
        allocator = root / "bin/hw/android.hardware.graphics.allocator-service.ranchu"
        mapper = root / "lib64/hw/mapper.ranchu.so"
        for path in allocator, mapper:
            path.parent.mkdir(parents=True)
        allocator.write_bytes(b"service")
        header = "Machine: AArch64\n  LOAD 0x0 0x4000\n(NEEDED) [libOpenglSystemCommon.so]\n"
        service = header + "UND AServiceManager_addService\n"
        library = header + "15 AIMapper_loadIMapper@@LIBIMAPPER\n"
        with patch("subprocess.check_output", return_value=service), self.assertRaises(FileNotFoundError):
            egl.stage_goldfish(self.root, self.original, root)
        mapper.write_bytes(b"mapper")
        for invalid in (service, library.replace("0x4000", "0x1000"),
                        library.replace("AArch64", "ARM"), library + "(NEEDED) [libunknown.so]"):
            with patch("subprocess.check_output", side_effect=[service, invalid]), self.assertRaises(ValueError):
                egl.stage_goldfish(self.root, self.original, root)
            self.assertFalse((self.root / "allocator.ranchu").exists())
            self.assertFalse((self.root / "goldfish_pins.rs").exists())
        with patch("subprocess.check_output", side_effect=[service, library]):
            egl.stage(self.root, ranchu=root)
        pins = (self.root / "goldfish_pins.rs").read_text(encoding="ascii")
        for staged, source in (("allocator.ranchu", allocator), ("mapper.ranchu.so", mapper)):
            self.assertIn(f'include_bytes!("{staged}")', pins)
            self.assertEqual((self.root / staged).read_bytes(), source.read_bytes())
        self.assertNotIn(str(root), pins)

    def test_asg_driver_requires_its_own_notice_abi_and_vendor_dependencies(self):
        mesa = self.root / "local-mesa"
        mesa.mkdir()
        (mesa / "vulkan.ranchu.so").write_bytes(b"test HAL")
        notice = mesa / "NOTICE.txt"
        with self.assertRaises(FileNotFoundError):
            egl.stage_goldfish(self.root, self.original, mesa=mesa)
        notice.write_text("  \n", encoding="utf-8")
        with self.assertRaises(ValueError):
            egl.stage_goldfish(self.root, self.original, mesa=mesa)
        notice.write_text("test license", encoding="utf-8")
        elf = ("Machine: AArch64\n  LOAD 0 0x4000\n(SONAME) [vulkan.ranchu.so]\n"
               "(NEEDED) [libOpenglCodecCommon.so]\n(NEEDED) [libbase.so]\n"
               "(NEEDED) [libdrm.so]\n(NEEDED) [libz.so]\n(NEEDED) [libzstd.so]\n"
               "(NEEDED) [libcutils.so]\n(NEEDED) [libhardware.so]\n"
               "(NEEDED) [liblog.so]\n(NEEDED) [libnativewindow.so]\n"
               "(NEEDED) [libsync.so]\n(NEEDED) [libc++.so]\n"
               "248 OBJECT GLOBAL DEFAULT 24 HMI\n")
        for invalid in (elf.replace("24 HMI", "UND HMI"), elf.replace("vulkan.", "vulkan.bad."),
                        elf.replace("AArch64", "ARM"),
                        elf.replace("0x4000", "0x1000"), elf.replace("libOpenglCodecCommon", "other"),
                        elf + "(NEEDED) [unexpected.so]\n",
                        elf + "(NEEDED) [NOTICE.xml.gz]\n",
                        elf + "(NEEDED) [vulkan.ranchu.so]\n"):
            with patch("subprocess.check_output", return_value=invalid), self.assertRaises(ValueError):
                egl.stage_goldfish(self.root, self.original, mesa=mesa)
            self.assertFalse((self.root / "mesa.ranchu").exists())
        with patch("subprocess.check_output", return_value=elf):
            egl.stage_goldfish(self.root, self.original, mesa=mesa)
        pins = (self.root / "goldfish_pins.rs").read_text(encoding="ascii")
        self.assertIn('Some(include_bytes!("mesa.ranchu"))', pins)
        self.assertIn('"vulkan.ranchu.so"', pins)
        self.assertNotIn(str(mesa), pins)
        self.assertEqual((self.root / "mesa.ranchu").read_bytes(), b"test HAL")

    def test_invalid_ranchu_does_not_publish_mesa(self):
        mesa = self.root / "local-mesa"
        mesa.mkdir()
        (mesa / "vulkan.ranchu.so").write_bytes(b"test HAL")
        (mesa / "NOTICE.txt").write_text("test license", encoding="utf-8")
        elf = ("Machine: AArch64\n  LOAD 0 0x4000\n(SONAME) [vulkan.ranchu.so]\n"
               "(NEEDED) [libOpenglCodecCommon.so]\n"
               "248 OBJECT GLOBAL DEFAULT 24 HMI\n")
        ranchu = self.root / "out"
        allocator = ranchu / "bin/hw/android.hardware.graphics.allocator-service.ranchu"
        mapper = ranchu / "lib64/hw/mapper.ranchu.so"
        for path in (allocator, mapper):
            path.parent.mkdir(parents=True)
        allocator.write_bytes(b"service")
        mapper.write_bytes(b"mapper")
        with patch("subprocess.check_output", side_effect=[elf, "invalid"]):
            with self.assertRaises(ValueError):
                egl.stage_goldfish(self.root, self.original, ranchu=ranchu, mesa=mesa)
        self.assertFalse((self.root / "mesa.ranchu").exists())
        self.assertFalse((self.root / "allocator.ranchu").exists())
        self.assertFalse((self.root / "mapper.ranchu.so").exists())
        self.assertFalse((self.root / "goldfish_pins.rs").exists())

    def test_radio_hal_bundle_is_separate_from_graphics(self):
        goldfish = runpy.run_path(str(HERE / "goldfish-stage.py"))
        pins = goldfish["pinned_files"](radios=True)
        self.assertEqual(len(pins), 16)
        for group, folder in (
            ("RADIOS", "bin/hw"),
            ("RADIO_FEATURES", "etc/permissions"),
            ("RADIO_CONFIG", "etc/vintf/manifest"),
            ("RADIO_INIT", "etc/init"),
        ):
            for name in goldfish[group]:
                self.assertIn(name, pins)
                self.assertEqual(goldfish["source"](name), f"{folder}/{name}")
        self.assertIn("NOTICE.xml.gz", pins)
        self.assertNotIn("android.hardware.wifi.direct.xml", pins)
        with self.assertRaisesRegex(ValueError, "separate profiles"):
            goldfish["pinned_files"](radios=True, vulkan=True)

    def test_without_mesa_keeps_the_stock_vulkan_profile(self):
        egl.stage_goldfish(self.root, self.original)
        pins = (self.root / "goldfish_pins.rs").read_text(encoding="ascii")
        self.assertIn("const ASG_VULKAN: Option<&[u8]> = None;", pins)
        self.assertFalse((self.root / "mesa.ranchu").exists())
        self.assertEqual(pins.count("    (\""), 47 + 50 + 16)
        self.assertIn('("vulkan.ranchu.so", 2967704,', pins)
        self.assertIn('("libOpenglCodecCommon.so", 201200,', pins)

    def test_framework_keeps_effects_and_opens_vulkan_after_fork(self):
        egl.stage(self.root)
        goldfish = (self.root / "goldfish.rc").read_text(encoding="utf-8")
        framework = (HERE / "openavm-display.rc").read_text(encoding="utf-8")
        self.assertNotIn("ro.zygote.disable_gl_preload", (self.root / "goldfish.prop").read_text())
        early = "on early-init && property:ro.hardware.vulkan=ranchu"
        self.assertIn(early + "\n    setprop debug.renderengine.backend skiavkthreaded", goldfish)
        self.assertIn(early + " && property:ro.zygote.disable_gl_preload=1\n"
                      "    setprop debug.hwui.renderer skiavk", goldfish)
        self.assertEqual(goldfish.count("setprop debug.hwui.renderer skiavk"), 1)
        for event, renderer in (("init.svc.zygote=running", "skiagl"),
                                ("sys.system_server.start_count=*", "skiavk")):
            self.assertIn(f"on property:{event} && property:ro.hardware.vulkan=ranchu\n"
                          f"    setprop debug.hwui.renderer {renderer}", framework)
        for name in ("persist.sys.force_ignore_blur", "ro.surface_flinger.supports_background_blur"):
            self.assertNotIn(name, goldfish + framework)

    def test_only_framework_ranchu_disables_per_uid_frame_rate_divisors(self):
        egl.stage(self.root)
        framework = (HERE / "openavm-display.rc").read_text(encoding="utf-8")
        override = "ro.surface_flinger.enable_frame_rate_override"
        self.assertIn("on early-init && property:ro.hardware.egl=emulation\n"
                      f"    setprop {override} false", framework)
        self.assertEqual(framework.count(override), 1)
        for name in ("goldfish.rc", "goldfish.prop"):
            self.assertNotIn(override, (self.root / name).read_text(encoding="utf-8"))

    def test_primary_display_uses_the_negotiated_hwc_rate(self):
        egl.stage(self.root)
        config = (self.root / "display_port_0.xml").read_text(encoding="utf-8")
        for hz in (10, 60, 90, 120, 144, 165, 240):
            display = ET.fromstring(config.format(hz=hz))
            self.assertEqual(display.tag, "displayConfiguration")
            self.assertEqual([node.tag for node in display], ["refreshRate"])
            self.assertEqual([(node.tag, node.text) for node in display[0]], [
                ("defaultRefreshRate", str(hz)), ("defaultPeakRefreshRate", str(hz)),
            ])

    def test_vendor_overlays_leave_task_previews_to_the_rom(self):
        # Inspect the overlays selected for packaging, not local experiments.
        build = (HERE.parent / "build-appos-runtime.sh").read_text(encoding="utf-8")
        overlays = re.findall(r'"\$ROOT/scripts/appos/([\w-]+-overlay)"', build)
        self.assertIn("network-overlay", overlays)
        for overlay in overlays:
            for item in ET.parse(HERE / overlay / "res/xml/overlays.xml").getroot():
                self.assertNotIn("TaskSnapshot", item.get("target"), overlay)
        vendor = (HERE / "openavm_vendor.rs").read_text(encoding="utf-8")
        self.assertNotIn("OpenAvmSnapshots.apk", vendor)

    def test_native_composer_pins_are_the_original_private_cache(self):
        raw = egl.COMPOSER.read_text(encoding="utf-8")
        pins = egl.composer_pins(raw)
        self.assertIn('("android.hardware.composer.hwc3-service.drm", 512392, "fa84075c', pins)
        self.assertIn('("NOTICE.html.gz", 74896, "40e4c893', pins)
        self.assertEqual(pins.count('    ("'), 15)
        for invalid in (raw.replace("512_392", "1_000_000"),
                        raw.replace("libui.so", "liblz4.so"),
                        raw.replace("libui.so", "../libui.so"),
                        raw.replace("40e4c893", ""),
                        raw.replace("NOTICE to", "UNKNOWN to")):
            with self.assertRaises(ValueError):
                egl.composer_pins(invalid)

    def test_verified_companion_sets_without_embedding_payloads(self):
        raw = (HERE / "companion-17174557.txt").read_bytes().replace(b"\r\n", b"\n")
        pins = egl.companion_pins(raw)
        self.assertEqual(pins, egl.companion_pins(raw.replace(b"\n", b"\r\n")))
        health, power = pins.split("const POWER_PINS")
        self.assertEqual(health.count('    ("'), 4)
        self.assertIn('("android.hardware.health-service.cuttlefish", 408632, "cecf1213', health)
        self.assertEqual(power.count('    ("'), 7)
        self.assertIn('("android.hardware.power-service.example", 69632, "a2088236', power)
        self.assertNotIn("stats-service", power)
        egl.stage(self.root)
        self.assertIn(pins, (self.root / "composer_pins.rs").read_text(encoding="ascii"))
        self.assertFalse(any(self.root.rglob("*power-service*")))

    def test_rejects_changed_companion_manifest(self):
        raw = (HERE / "companion-17174557.txt").read_bytes()
        for bad in (raw[1:], raw + raw, raw.replace(b"libfmq.so", b"../libfmq.so")):
            with self.assertRaisesRegex(ValueError, "companion manifest"):
                egl.companion_pins(bad)

    def test_audio_service_pair_and_policy_are_local_only(self):
        raw = (HERE / "audio-17174557.txt").read_bytes()
        pins = egl.companion_pins(raw, audio=True)
        self.assertEqual(pins.count('    ("'), 42)
        for name in ("android.hardware.audio.service-aidl.example",
                     "android.hardware.audio.effect.service-aidl.example",
                     "android.hardware.audio.service-aidl.xml", "audio_policy_configuration.xml",
                     "audio_effects_config.xml", "NOTICE.html.gz", "NOTICE.xml.gz"):
            self.assertIn(f'("{name}",', pins)
        for excluded in ("liberaser.so", "libtflite.so", "libfmq.so", "libutils.so"):
            self.assertNotIn(excluded, pins)
        with self.assertRaisesRegex(ValueError, "companion manifest"):
            egl.companion_pins(raw.replace(b"libxml2.so", b"libevil.so"), audio=True)
        egl.stage(self.root)
        self.assertIn(pins, (self.root / "composer_pins.rs").read_text(encoding="ascii"))
        self.assertFalse(any(self.root.rglob("android.hardware.audio*")))

    def gralloc_copy(self):
        assets = self.root / "assets"
        for folder in ("probes/allocator", "probes/allocator-vendor", "probes/mapper",
                       "probes/minigbm", "licenses/minigbm"):
            shutil.copytree(egl.ASSETS / folder, assets / folder)
        return assets

    def test_rejects_wrong_mapper(self):
        assets = self.gralloc_copy()
        (assets / "probes/mapper/mapper.minigbm.so").write_bytes(b"invalid")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            egl.gralloc(self.root, assets)
        self.assertFalse((self.root / "openavm_egl.rs").exists())

    def test_rejects_wrong_gralloc_notice(self):
        assets = self.gralloc_copy()
        (assets / "licenses/minigbm/libdrm.txt").write_bytes(b"invalid")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            egl.gralloc(self.root, assets)
        self.assertFalse((self.root / "openavm_egl.rs").exists())

    def test_refuses_existing_apex_selection(self):
        self.prop.write_bytes(self.original + b"ro.vulkan.apex=com.example\n")
        with self.assertRaises(ValueError):
            egl.stage(self.root)
        self.assertFalse((self.root / "egl").exists())

    def test_refuses_existing_output_directory(self):
        (self.root / "egl").mkdir()
        with self.assertRaises(FileExistsError):
            egl.stage(self.root)
        self.assertEqual(self.prop.read_bytes(), self.original)

    def test_corruption_does_not_publish_driver_property(self):
        copy = self.root / "assets"
        for name in ("licenses/swiftshader/LICENSE.txt", "probes/swiftshader.sha256"):
            (copy / name).parent.mkdir(parents=True)
            shutil.copyfile(egl.ASSETS / name, copy / name)
        (copy / "probes/swiftshader/lib64").mkdir(parents=True)
        (copy / "probes" / egl.DRIVER).write_bytes(b"invalid")
        with self.assertRaisesRegex(ValueError, "SHA-256"):
            egl.stage(self.root, copy)
        self.assertEqual(self.prop.read_bytes(), self.original)


if __name__ == "__main__":
    unittest.main()
