import unittest

import prepare_synthetic_ab as prep
import reference_model as model


class ReferenceModelTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dataset = prep.load_dataset()

    def test_all_sixteen_fixture_scenarios_match_reference_semantics(self):
        self.assertEqual(len(self.dataset["scenarios"]), 16)
        for scenario in self.dataset["scenarios"]:
            with self.subTest(scenario=scenario["id"]):
                model.run_scenario(self.dataset, scenario)

    def test_manual_pairing_is_local_and_not_exported(self):
        runner = model.ScenarioRunner(self.dataset)
        a = runner._new_store("A", ["A-sametext-001", "A-sametext-002", "A-sametext-003", "A-sametext-004"])
        b = runner._new_store("B", ["B-sametext-001", "B-sametext-002"])
        a.import_bundle(b.export_bundle())
        self.assertEqual(a.counts()["live_messages"], 6)
        a.link_observations("A-sametext-001", "B-sametext-001")
        linked = a.counts()
        self.assertEqual(linked["live_messages"], 5)
        self.assertEqual(linked["live_observations"], 6)
        self.assertEqual(linked["linked_groups"], [["A-sametext-001", "B-sametext-001"]])
        fresh = model.SyncStore("fresh", runner.registry)
        fresh.import_bundle(a.export_bundle())
        restored = fresh.counts()
        self.assertEqual(restored["live_messages"], 6)
        self.assertEqual(restored["live_observations"], 6)
        self.assertEqual(restored["linked_groups"], [])

    def test_manual_room_attribution_is_local_and_revocable(self):
        runner = model.ScenarioRunner(self.dataset)
        a = runner._new_store("A", ["A-core-001", "A-unknown-001"])
        a.attribute("A-unknown-001", "room_personal_family")
        attributed = a.counts()
        self.assertEqual((attributed["known_rooms"], attributed["live_messages"], attributed["unresolved_entries"]), (1, 2, 0))
        self.assertEqual(attributed["rooms"]["room_personal_family"]["live_messages"], 2)
        fresh = model.SyncStore("fresh", runner.registry)
        fresh.import_bundle(a.export_bundle())
        restored = fresh.counts()
        self.assertEqual((restored["known_rooms"], restored["live_messages"], restored["unresolved_entries"]), (1, 2, 1))
        a.unattribute("A-unknown-001")
        self.assertEqual(a.counts()["unresolved_entries"], 1)

    def test_local_tombstone_blocks_late_and_replayed_observation_without_export(self):
        runner = model.ScenarioRunner(self.dataset)
        b = runner._new_store("B", ["B-core-001"])
        b.delete_by_ref("m_shared", "LOCAL")
        deleted = b.counts()
        self.assertEqual((deleted["live_messages"], deleted["live_observations"], deleted["tombstones"], deleted["exportable_tombstones"]), (0, 0, 1, 0))
        self.assertEqual(b.export_bundle().tombstones, ())
        late = model.Bundle((runner.obs_by_id["A-core-002"],), ())
        result = b.import_bundle(late)
        self.assertEqual((result.new_observations, result.new_messages), (0, 0))
        self.assertEqual(b.counts()["live_observations"], 0)

    def test_cross_account_link_is_refused_without_mutation(self):
        runner = model.ScenarioRunner(self.dataset)
        a = runner._new_store("A", ["A-account-001", "A-account-002"])
        before = a.snapshot()
        with self.assertRaises(model.ModelError) as raised:
            a.link_rooms("room_personal_family", "room_work_family")
        self.assertEqual(raised.exception.code, "CROSS_ACCOUNT_LINK_REFUSED")
        self.assertEqual(a.snapshot(), before)


if __name__ == "__main__":
    unittest.main()
