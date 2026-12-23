"""Tests for the implementation-independent synthetic A/B fixture tooling."""

from __future__ import annotations

import copy
import json
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

import prepare_synthetic_ab as prep  # noqa: E402

crypto = prep.crypto
contract = prep.contract
TEST_ITERATIONS = crypto.MIN_ITERATIONS


class DatasetValidationTests(unittest.TestCase):
    def setUp(self) -> None:
        self.dataset = prep.load_dataset()

    def test_committed_dataset_is_valid_and_covers_the_ticket(self) -> None:
        summary = prep.validate_dataset(self.dataset)
        self.assertEqual(summary["devices"], 2)
        self.assertEqual(summary["accounts"], 2)
        self.assertEqual(summary["rooms"], 2)
        self.assertEqual(summary["observations"], 24)
        self.assertEqual(summary["logical_messages"], 23)
        self.assertEqual(summary["scenarios"], 16)
        scenario_ids = {scenario["id"] for scenario in self.dataset["scenarios"]}
        self.assertEqual(
            scenario_ids,
            {
                "core_first_delivery",
                "same_name_accounts",
                "relogin_same_account",
                "same_text_multiples",
                "unknown_account_attribution",
                "out_of_order_clocks",
                "wrong_password_atomic",
                "tampered_or_truncated_atomic",
                "unsupported_version_atomic",
                "mid_transaction_interruption_atomic",
                "insufficient_capacity_atomic",
                "local_delete_old_bundle_replay",
                "both_end_delete_old_bundle_replay",
                "legacy_v1_import_replay_and_delete",
                "upgrade_restore_no_silent_loss",
                "restore_new_format_attributed_no_silent_loss",
            },
        )

    def test_upgrade_does_not_invent_attribution_missing_from_v6(self) -> None:
        upgrade = next(s for s in self.dataset["scenarios"] if s["id"] == "upgrade_restore_no_silent_loss")
        self.assertNotIn("initial_expected", upgrade)
        upgraded = upgrade["steps"][0]["expected"]["B"]
        self.assertEqual(upgraded["known_rooms"], 0)
        self.assertEqual(upgraded["live_messages"], 10)
        self.assertEqual(upgraded["live_observations"], 10)
        self.assertEqual(upgraded["unresolved_entries"], 10)
        self.assertEqual(upgraded["attribution"], "LEGACY_UNATTRIBUTED")
        self.assertTrue(upgraded["existing_rows_preserved"])
        restored = upgrade["steps"][1]["expected"]["fresh"]
        self.assertEqual((restored["known_rooms"], restored["live_messages"], restored["live_observations"], restored["unresolved_entries"]), (0, 10, 10, 10))

    def test_new_format_restore_keeps_account_scoped_attribution(self) -> None:
        restore = next(s for s in self.dataset["scenarios"] if s["id"] == "restore_new_format_attributed_no_silent_loss")
        expected = (2, 10, 10, 1)
        before = restore["initial_expected"]["B"]
        after = restore["steps"][0]["expected"]["fresh"]
        self.assertEqual(tuple(before[k] for k in ("known_rooms", "live_messages", "live_observations", "unresolved_entries")), expected)
        self.assertEqual(tuple(after[k] for k in ("known_rooms", "live_messages", "live_observations", "unresolved_entries")), expected)

    def test_two_rooms_share_title_and_raw_thread_id_but_not_account(self) -> None:
        rooms = {room["room_ref"]: room for room in self.dataset["rooms"]}
        personal = rooms["room_personal_family"]
        work = rooms["room_work_family"]
        self.assertEqual(personal["thread_title"], work["thread_title"])
        self.assertEqual(personal["thread_id"], work["thread_id"])
        self.assertEqual(personal["source_application"], work["source_application"])
        self.assertNotEqual(personal["account_id"], work["account_id"])

    def test_core_each_device_has_one_exclusive_and_one_shared(self) -> None:
        core = next(s for s in self.dataset["scenarios"] if s["id"] == "core_first_delivery")
        obs = {o["observation_id"]: o for o in self.dataset["observations"]}
        for device, exclusive_ref in (("A", "m_a_only"), ("B", "m_b_only")):
            own = [obs[obs_id] for obs_id in core["start"][device]]
            self.assertEqual(len(own), 2)
            self.assertEqual({o["device"] for o in own}, {device})
            self.assertIn(exclusive_ref, {o["message_ref"] for o in own})
            self.assertIn("m_shared", {o["message_ref"] for o in own})
        shared = [o for o in obs.values() if o["message_ref"] == "m_shared"]
        self.assertEqual({o["device"] for o in shared}, {"A", "B"})
        self.assertEqual({o["platform_message_id"] for o in shared}, {"line:personal:family:0002"})
        self.assertEqual({o["body"] for o in shared}, {"[SYNTH AB] 兩端共同收到的訊息"})
        self.assertNotEqual(shared[0]["received_at"], shared[1]["received_at"])

    def test_unidentified_same_text_observations_are_never_grouped(self) -> None:
        same_text = [o for o in self.dataset["observations"] if "sametext" in o["observation_id"]]
        self.assertEqual(len(same_text), 6)
        self.assertEqual({o["body"] for o in same_text}, {"[SYNTH] 好"})
        self.assertEqual({o["sender"] for o in same_text}, {"[SYNTH] 乙"})
        self.assertEqual({o["source_timestamp"] for o in same_text}, {1760000300000})
        unidentified = [o for o in same_text if o["platform_message_id"] is None]
        self.assertEqual(len(unidentified), 4)
        self.assertEqual(len({o["message_ref"] for o in unidentified}), 4)
        identified = [o for o in same_text if o["platform_message_id"] is not None]
        self.assertEqual(len({o["message_ref"] for o in identified}), 2)
        self.assertEqual(len({o["platform_message_id"] for o in identified}), 2)

    def test_clock_fixture_has_arrival_order_different_from_source_order(self) -> None:
        clock = [o for o in self.dataset["observations"] if "clock" in o["observation_id"]]
        by_device = {}
        for obs in clock:
            by_device.setdefault(obs["device"], []).append(obs)
        self.assertEqual([o["message_ref"] for o in by_device["A"]], ["m_clock_late", "m_clock_early", "m_clock_middle"])
        received = [o["received_at"] for o in by_device["A"]]
        self.assertEqual(received, sorted(received))
        self.assertNotEqual([o["source_timestamp"] for o in by_device["A"]], sorted(o["source_timestamp"] for o in by_device["A"]))
        self.assertEqual([o["source_timestamp"] for o in by_device["B"]], [1760000502000, 1760000502000])
        tied = [o for o in clock if o["source_timestamp"] == 1760000502000]
        self.assertEqual(
            [o["message_ref"] for o in sorted(tied, key=lambda o: o["platform_message_id"])],
            ["m_clock_middle", "m_clock_tie_B1", "m_clock_tie_B2"],
        )

    def test_non_synthetic_body_is_rejected(self) -> None:
        broken = copy.deepcopy(self.dataset)
        broken["observations"][0]["body"] = "looks like a real private message"
        with self.assertRaises(prep.FixtureError):
            prep.validate_dataset(broken)

    def test_reused_platform_id_for_different_message_is_rejected(self) -> None:
        broken = copy.deepcopy(self.dataset)
        shared = next(o for o in broken["observations"] if o["observation_id"] == "B-core-002")
        shared["platform_message_id"] = "line:personal:family:0002"
        with self.assertRaises(prep.FixtureError):
            prep.validate_dataset(broken)

    def test_initial_expectation_mismatch_is_rejected(self) -> None:
        broken = copy.deepcopy(self.dataset)
        broken["scenarios"][0]["initial_expected"]["A"]["live_messages"] = 99
        with self.assertRaises(prep.FixtureError):
            prep.validate_dataset(broken)


class LegacyPackageTests(unittest.TestCase):
    def setUp(self) -> None:
        self.dataset = prep.load_dataset()
        self.devices = self.dataset["devices"]

    def test_legacy_conversation_id_matches_android_key(self) -> None:
        room = next(r for r in self.dataset["rooms"] if r["room_ref"] == "room_personal_family")
        self.assertEqual(
            prep.legacy_conversation_id(room),
            "jp.naver.line.android\x00family\x00[SYNTH] 家人群",
        )

    def test_generated_packages_round_trip_and_negative_cases_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pic6-") as tmp:
            out = Path(tmp)
            result = prep.generate(self.dataset, out, TEST_ITERATIONS)
            manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
            expected = json.loads((out / "legacy-v1-expected.json").read_text(encoding="utf-8"))
            self.assertEqual(manifest, result["manifest"])
            self.assertTrue(manifest["synthetic_only"])
            self.assertEqual(manifest["kdf_iterations"], TEST_ITERATIONS)
            self.assertEqual(manifest["dataset_sha256"], prep.sha256_hex(prep.DEFAULT_DATASET.read_bytes()))
            self.assertEqual(len(manifest["legacy_v1_exports"]), 1)
            self.assertEqual(len(manifest["negative_exports"]), 3)

            for item in manifest["legacy_v1_exports"]:
                raw = (out / item["file"]).read_bytes()
                self.assertEqual(len(raw), item["bytes"])
                self.assertEqual(prep.sha256_hex(raw), item["sha256"])
                self.assertTrue(raw.startswith(crypto.MAGIC))
                passphrase = self.devices[item["device"]]["passphrase"]
                plaintext = crypto.decrypt_bundle(raw, passphrase)
                bundle = contract.parse(plaintext)
                self.assertEqual(bundle.schema_version, 1)
                self.assertEqual(bundle.source_device_id, item["source_device_id"])
                self.assertEqual(bundle.to_dict(), expected["exports"][item["file"]]["bundle"])
                self.assertEqual(len(bundle.messages), 1)
                message = bundle.messages[0]
                self.assertEqual(
                    message.message_id,
                    contract.compute_message_id(
                        message.conversation_id,
                        message.source_application,
                        message.source_timestamp,
                        message.body,
                    ),
                )
                self.assertTrue(message.body.startswith("[SYNTH"))
                self.assertEqual(item["observations"][0]["legacy_message_id"], message.message_id)
                with self.assertRaises(crypto.DecryptionError):
                    crypto.decrypt_bundle(raw, self.dataset["wrong_passphrase"])

            for item in manifest["negative_exports"]:
                raw = (out / item["file"]).read_bytes()
                self.assertEqual(prep.sha256_hex(raw), item["sha256"])
                self.assertEqual(len(raw), item["bytes"])
                passphrase = self.devices["A"]["passphrase"]
                if item["expected_error"] == "UNSUPPORTED_VERSION":
                    with self.assertRaises(crypto.UnsupportedVersionError):
                        crypto.decrypt_bundle(raw, passphrase)
                else:
                    with self.assertRaises(crypto.DecryptionError):
                        crypto.decrypt_bundle(raw, passphrase)
                    self.assertNotEqual(raw, (out / item["source"]).read_bytes())

    def test_fresh_encryptions_are_salted_but_decode_to_same_oracle(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pic6a-") as first, tempfile.TemporaryDirectory(prefix="pic6b-") as second:
            one = prep.generate(self.dataset, Path(first), TEST_ITERATIONS)["manifest"]
            two = prep.generate(self.dataset, Path(second), TEST_ITERATIONS)["manifest"]
            first_item = one["legacy_v1_exports"][0]
            second_item = two["legacy_v1_exports"][0]
            self.assertNotEqual(first_item["sha256"], second_item["sha256"])
            passphrase = self.devices["A"]["passphrase"]
            decoded = [
                contract.serialize(contract.parse(crypto.decrypt_bundle((Path(root) / first_item["file"]).read_bytes(), passphrase)))
                for root in (first, second)
            ]
            self.assertEqual(decoded[0], decoded[1])

    def test_check_only_writes_nothing(self) -> None:
        with tempfile.TemporaryDirectory(prefix="pic6c-") as tmp:
            out = Path(tmp) / "should-not-exist"
            self.assertEqual(prep.main(["--out", str(out), "--check-only"]), 0)
            self.assertFalse(out.exists())


if __name__ == "__main__":
    unittest.main()
