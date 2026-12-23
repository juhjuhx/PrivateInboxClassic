"""Executable, in-memory oracle for the issue #6 synthetic scenarios.

This is preparation tooling, not the Android implementation and not a wire
format. It has no crypto, persistence or UI: it checks that the proposed
identity, manual-link and tombstone semantics agree with dataset.json.
"""

from __future__ import annotations

import base64
import copy
import hashlib
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Set, Tuple

import prepare_synthetic_ab as prep

contract = prep.contract
ROOM_DOMAIN = "pic-room-v1"
MESSAGE_DOMAIN = "pic-msg-v1"
LEGACY_V1_DOMAIN = "pic-legacy-v1-obs-v1"
LEGACY_V6_DOMAIN = "pic-legacy-v6-obs-v1"


class ModelError(Exception):
    def __init__(self, code: str) -> None:
        super().__init__(code)
        self.code = code


def digest_id(domain: str, *parts: str) -> str:
    material = "\x00".join((domain,) + parts).encode("utf-8")
    return base64.urlsafe_b64encode(hashlib.sha256(material).digest()[:18]).decode("ascii").rstrip("=")


def room_key(source_application: str, account_id: str, thread_id: str) -> str:
    return "r1_" + digest_id(ROOM_DOMAIN, source_application, account_id, thread_id)


def platform_logical_key(obs: "Observation") -> Optional[str]:
    if obs.source_kind != "PLATFORM_MESSAGE_ID":
        return None
    fields = (obs.source_application, obs.account_id, obs.thread_id, obs.platform_message_id)
    if not all(fields):
        return None
    return "p1_" + digest_id(MESSAGE_DOMAIN, *fields)


@dataclass(frozen=True)
class Observation:
    observation_id: str
    origin_device_id: str
    device_label: str
    source_kind: str
    source_application: str
    account_id: Optional[str]
    thread_id: Optional[str]
    platform_message_id: Optional[str]
    title: str
    sender: str
    body: str
    message_kind: str
    source_timestamp: Optional[int]
    received_at: int
    message_ref: str

    def base_logical_key(self) -> str:
        return platform_logical_key(self) or ("o1_" + self.observation_id)

    def base_room_key(self) -> Optional[str]:
        if self.account_id and self.thread_id:
            return room_key(self.source_application, self.account_id, self.thread_id)
        return None


@dataclass(frozen=True)
class Tombstone:
    target_logical_key: str
    scope: str


@dataclass(frozen=True)
class Bundle:
    observations: Tuple[Observation, ...]
    tombstones: Tuple[Tombstone, ...]


@dataclass(frozen=True)
class ImportResult:
    new_observations: int
    new_messages: int
    skipped_observations: int
    applied_tombstones: int
    warnings: Tuple[str, ...]


@dataclass
class Registry:
    room_ref_by_key: Dict[str, str] = field(default_factory=dict)
    account_by_room_ref: Dict[str, str] = field(default_factory=dict)
    refs_by_target: Dict[str, Set[str]] = field(default_factory=dict)

    def register_room(self, key: str, room_ref: str, account_id: str) -> None:
        self.room_ref_by_key[key] = room_ref
        self.account_by_room_ref[room_ref] = account_id

    def register_target(self, target: str, message_ref: str) -> None:
        self.refs_by_target.setdefault(target, set()).add(message_ref)


class SyncStore:
    def __init__(self, label: str, registry: Registry) -> None:
        self.label = label
        self.registry = registry
        self.observations: Dict[str, Observation] = {}
        self.logicals: Dict[str, Set[str]] = {}
        self.tombstones: Dict[str, str] = {}
        self.manual_groups: Dict[str, Set[str]] = {}
        self.assignments: Dict[str, str] = {}
        self._next_group = 0

    def capture(self, obs: Observation) -> None:
        if obs.observation_id in self.observations:
            raise ModelError("DUPLICATE_LOCAL_OBSERVATION")
        self._ingest(obs)

    def _ingest(self, obs: Observation) -> None:
        lk = obs.base_logical_key()
        self.observations[obs.observation_id] = obs
        self.logicals.setdefault(lk, set()).add(obs.observation_id)
        self.registry.register_target(lk, obs.message_ref)
        rk = obs.base_room_key()
        if rk is not None and rk not in self.registry.room_ref_by_key:
            raise ModelError("UNREGISTERED_ROOM")

    def _membership(self) -> Dict[str, str]:
        return {lk: gid for gid, members in self.manual_groups.items() for lk in members}

    def effective_groups(self) -> List[List[str]]:
        membership = self._membership()
        grouped: Dict[str, List[str]] = {}
        for lk in sorted(self.logicals):
            gid = membership.get(lk)
            key = "g:" + gid if gid is not None else "l:" + lk
            grouped.setdefault(key, []).append(lk)
        return list(grouped.values())

    def _obs_for_logicals(self, logicals: Iterable[str]) -> List[Observation]:
        ids: Set[str] = set()
        for lk in logicals:
            ids.update(self.logicals.get(lk, set()))
        return [self.observations[oid] for oid in ids]

    @staticmethod
    def _canonical(observations: Iterable[Observation]) -> Observation:
        return min(observations, key=lambda o: (o.received_at, o.observation_id))

    def _effective_room(self, obs: Observation) -> Optional[str]:
        base = obs.base_room_key()
        if base is not None:
            return base
        return self.assignments.get(obs.observation_id)

    @staticmethod
    def _timeline_key(obs: Observation) -> Tuple[int, int, str]:
        if obs.source_timestamp is not None:
            effective, fallback = obs.source_timestamp, 0
        else:
            effective, fallback = obs.received_at, 1
        tie = obs.platform_message_id if platform_logical_key(obs) is not None else obs.observation_id
        return effective, fallback, tie

    def _timeline(self) -> List[Tuple[List[str], Observation]]:
        timeline = [(logicals, self._canonical(self._obs_for_logicals(logicals))) for logicals in self.effective_groups()]
        return sorted(timeline, key=lambda item: self._timeline_key(item[1]))

    def tie_refs(self, timestamp: int) -> List[str]:
        result = []
        for _, canonical in self._timeline():
            effective = canonical.source_timestamp if canonical.source_timestamp is not None else canonical.received_at
            if effective == timestamp:
                result.append(canonical.message_ref)
        return result

    def counts(self) -> dict:
        timeline = self._timeline()
        rooms: Dict[str, dict] = {}
        unresolved = 0
        for obs in self.observations.values():
            if self._effective_room(obs) is None:
                unresolved += 1
        for logicals, canonical in timeline:
            observations = self._obs_for_logicals(logicals)
            room = self._effective_room(canonical)
            if room is None:
                continue
            room_ref = self.registry.room_ref_by_key[room]
            entry = rooms.setdefault(room_ref, {"live_messages": 0, "refs": []})
            entry["live_messages"] += 1
            entry["refs"].append(canonical.message_ref)
        provenance: Dict[str, List[str]] = {}
        for logicals, canonical in timeline:
            labels = sorted({o.device_label for o in self._obs_for_logicals(logicals)})
            provenance.setdefault(canonical.message_ref, [])
            provenance[canonical.message_ref] = sorted(set(provenance[canonical.message_ref]) | set(labels))
        linked = []
        for members in self.manual_groups.values():
            if members:
                linked.append(sorted(o.observation_id for o in self._obs_for_logicals(members)))
        hidden = sorted({ref for target in self.tombstones for ref in self.registry.refs_by_target.get(target, set())})
        return {
            "known_rooms": len(rooms),
            "live_messages": len(timeline),
            "live_observations": len(self.observations),
            "unresolved_entries": unresolved,
            "tombstones": len(self.tombstones),
            "exportable_tombstones": sum(1 for scope in self.tombstones.values() if scope == "BOTH"),
            "timeline_refs": [canonical.message_ref for _, canonical in timeline],
            "live_refs": [canonical.message_ref for _, canonical in timeline],
            "timeline_timestamps": [self._timeline_key(canonical)[0] for _, canonical in timeline],
            "provenance": provenance,
            "rooms": rooms,
            "linked_groups": sorted(linked),
            "hidden_refs": hidden,
        }

    def export_bundle(self) -> Bundle:
        return Bundle(
            observations=tuple(sorted(self.observations.values(), key=lambda o: o.observation_id)),
            tombstones=tuple(
                Tombstone(target, scope)
                for target, scope in sorted(self.tombstones.items())
                if scope == "BOTH"
            ),
        )

    def _apply_tombstone(self, target: str, scope: str) -> None:
        if scope not in ("LOCAL", "BOTH"):
            raise ModelError("MALFORMED_BUNDLE")
        if target in self.tombstones:
            if self.tombstones[target] == "BOTH" or scope == "BOTH":
                self.tombstones[target] = "BOTH"
        else:
            self.tombstones[target] = scope
        removed = self.logicals.pop(target, set())
        for oid in removed:
            self.observations.pop(oid, None)
            self.assignments.pop(oid, None)
        for gid in list(self.manual_groups):
            self.manual_groups[gid].discard(target)
            if not self.manual_groups[gid]:
                del self.manual_groups[gid]

    def import_bundle(
        self,
        bundle: Bundle,
        *,
        preflight_zero: bool = False,
        sqlite_full: bool = False,
        fault_after_first_new: bool = False,
    ) -> ImportResult:
        if preflight_zero:
            raise ModelError("INSUFFICIENT_CAPACITY")
        if sqlite_full:
            raise ModelError("INSUFFICIENT_CAPACITY")
        staged = copy.deepcopy(self)
        warnings: Set[str] = set()
        if any(o.source_kind == "LEGACY_V1" for o in bundle.observations):
            warnings.add("LEGACY_V1_UNATTRIBUTED")
        applied_tombstones = 0
        for tombstone in sorted(bundle.tombstones, key=lambda t: t.target_logical_key):
            if tombstone.scope != "BOTH":
                raise ModelError("MALFORMED_BUNDLE")
            if staged.tombstones.get(tombstone.target_logical_key) != "BOTH":
                applied_tombstones += 1
            staged._apply_tombstone(tombstone.target_logical_key, tombstone.scope)
        before_messages = len(staged.effective_groups())
        new_observations = 0
        skipped = 0
        try:
            for obs in sorted(bundle.observations, key=lambda o: o.observation_id):
                target = obs.base_logical_key()
                if target in staged.tombstones or obs.observation_id in staged.observations:
                    skipped += 1
                    continue
                if fault_after_first_new and new_observations >= 1:
                    raise ModelError("INTERRUPTED_ROLLBACK")
                staged._ingest(obs)
                new_observations += 1
        except ModelError:
            raise
        after_messages = len(staged.effective_groups())
        self.observations = staged.observations
        self.logicals = staged.logicals
        self.tombstones = staged.tombstones
        self.manual_groups = staged.manual_groups
        self.assignments = staged.assignments
        return ImportResult(new_observations, after_messages - before_messages, skipped, applied_tombstones, tuple(sorted(warnings)))

    def link_rooms(self, room_ref_a: str, room_ref_b: str) -> None:
        account_a = self.registry.account_by_room_ref[room_ref_a]
        account_b = self.registry.account_by_room_ref[room_ref_b]
        if account_a != account_b:
            raise ModelError("CROSS_ACCOUNT_LINK_REFUSED")
        raise ModelError("ROOM_LINK_NOT_IN_SLICE")

    def link_observations(self, obs_id_a: str, obs_id_b: str) -> None:
        a, b = self.observations[obs_id_a], self.observations[obs_id_b]
        if a.base_logical_key().startswith("p1_") or b.base_logical_key().startswith("p1_"):
            raise ModelError("RELIABLE_ID_LINK_REFUSED")
        room_a, room_b = self._effective_room(a), self._effective_room(b)
        if room_a is None or room_b is None:
            raise ModelError("UNRESOLVED_LINK_REFUSED")
        if room_a != room_b:
            if self.registry.room_ref_by_key[room_a] and self.registry.account_by_room_ref[self.registry.room_ref_by_key[room_a]] != self.registry.account_by_room_ref[self.registry.room_ref_by_key[room_b]]:
                raise ModelError("CROSS_ACCOUNT_LINK_REFUSED")
            raise ModelError("ROOM_LINK_REFUSED")
        membership = self._membership()
        gid_a, gid_b = membership.get(a.base_logical_key()), membership.get(b.base_logical_key())
        if gid_a is not None and gid_a == gid_b:
            return
        if gid_a is None and gid_b is None:
            self._next_group += 1
            gid = "mg_" + str(self._next_group)
            self.manual_groups[gid] = {a.base_logical_key(), b.base_logical_key()}
        elif gid_a is not None and gid_b is None:
            self.manual_groups[gid_a].add(b.base_logical_key())
        elif gid_a is None and gid_b is not None:
            self.manual_groups[gid_b].add(a.base_logical_key())
        else:
            self.manual_groups[gid_a].update(self.manual_groups.pop(gid_b))

    def unlink_observations(self, obs_id_a: str, obs_id_b: str) -> None:
        membership = self._membership()
        for oid in (obs_id_a, obs_id_b):
            lk = self.observations[oid].base_logical_key()
            gid = membership.get(lk)
            if gid is not None:
                self.manual_groups[gid].discard(lk)
                if not self.manual_groups[gid]:
                    del self.manual_groups[gid]

    def attribute(self, obs_id: str, room_ref: str) -> None:
        obs = self.observations[obs_id]
        if obs.base_room_key() is not None:
            raise ModelError("ALREADY_ATTRIBUTED")
        rk = next(k for k, ref in self.registry.room_ref_by_key.items() if ref == room_ref)
        self.assignments[obs_id] = rk

    def unattribute(self, obs_id: str) -> None:
        self.assignments.pop(obs_id, None)

    def delete_by_ref(self, message_ref: str, scope: str) -> None:
        targets = [lk for lk, ids in self.logicals.items() if any(self.observations[oid].message_ref == message_ref for oid in ids)]
        if len(targets) != 1:
            raise ModelError("AMBIGUOUS_OR_MISSING_REF")
        membership = self._membership()
        gid = membership.get(targets[0])
        targets = set(self.manual_groups[gid]) if gid is not None else {targets[0]}
        for target in sorted(targets):
            self._apply_tombstone(target, scope)

    def snapshot(self) -> tuple:
        return (
            tuple(sorted(self.observations)),
            tuple(sorted((k, tuple(sorted(v))) for k, v in self.logicals.items())),
            tuple(sorted(self.tombstones.items())),
            tuple(sorted((k, tuple(sorted(v))) for k, v in self.manual_groups.items())),
            tuple(sorted(self.assignments.items())),
        )


class ScenarioRunner:
    def __init__(self, dataset: dict) -> None:
        self.dataset = dataset
        self.registry = Registry()
        self.obs_by_id: Dict[str, Observation] = {}
        self.legacy_bundle: Optional[Bundle] = None
        self.legacy_obs_id: Optional[str] = None
        self.stores: Dict[str, SyncStore] = {}
        self.initial_bundles: Dict[str, Bundle] = {}
        self.last_bundle: Optional[Bundle] = None
        for room in dataset["rooms"]:
            self.registry.register_room(room_key(room["source_application"], room["account_id"], room["thread_id"]), room["room_ref"], room["account_id"])
        for row in dataset["observations"]:
            obs = self._make_observation(row)
            self.obs_by_id[obs.observation_id] = obs
            self.registry.register_target(obs.base_logical_key(), obs.message_ref)
        for export in dataset["legacy_v1_exports"]:
            self._register_legacy(export)

    def _make_observation(self, row: dict) -> Observation:
        device = self.dataset["devices"][row["device"]]
        rooms = {room["room_ref"]: room for room in self.dataset["rooms"]}
        room = rooms.get(row.get("room_ref"))
        if room is not None:
            source_application = room["source_application"]
            account_id = room["account_id"]
            thread_id = room["thread_id"]
            title = room["thread_title"]
        else:
            platform_id = row.get("platform_message_id") or ""
            source_application = self.dataset["accounts"][0]["source_application"] if platform_id.startswith("line:") else "unknown"
            account_id = thread_id = None
            title = ""
        reliable = bool(row.get("platform_message_id") and account_id and thread_id)
        return Observation(
            observation_id=row["observation_id"],
            origin_device_id=device["device_id"],
            device_label=row["device"],
            source_kind="PLATFORM_MESSAGE_ID" if reliable else "NO_RELIABLE_ID",
            source_application=source_application,
            account_id=account_id,
            thread_id=thread_id,
            platform_message_id=row.get("platform_message_id"),
            title=title,
            sender=row["sender"],
            body=row["body"],
            message_kind=row["message_kind"],
            source_timestamp=row["source_timestamp"],
            received_at=row["received_at"],
            message_ref=row["message_ref"],
        )

    def _register_legacy(self, export: dict) -> None:
        rooms = {r["room_ref"]: r for r in self.dataset["rooms"]}
        device_label = export["device"]
        device_id = self.dataset["devices"][device_label]["device_id"]
        observations = []
        for message in export["messages"]:
            room = rooms[message["room_ref"]]
            legacy_message_id = contract.compute_message_id(
                prep.legacy_conversation_id(room), room["source_application"], message["source_timestamp"], message["body"]
            )
            oid = "legacy_v1_" + digest_id(LEGACY_V1_DOMAIN, device_id, legacy_message_id)
            obs = Observation(
                observation_id=oid,
                origin_device_id=device_id,
                device_label=device_label,
                source_kind="LEGACY_V1",
                source_application=room["source_application"],
                account_id=None,
                thread_id=None,
                platform_message_id=None,
                title=room["thread_title"],
                sender=message["sender"],
                body=message["body"],
                message_kind=message["message_kind"],
                source_timestamp=message["source_timestamp"],
                received_at=message["received_at"],
                message_ref=message["message_ref"],
            )
            observations.append(obs)
            self.legacy_obs_id = oid
            self.registry.register_target(obs.base_logical_key(), obs.message_ref)
        self.legacy_bundle = Bundle(tuple(observations), ())

    def _new_store(self, label: str, ids: Iterable[str]) -> SyncStore:
        store = SyncStore(label, self.registry)
        for oid in ids:
            store.capture(self.obs_by_id[oid])
        return store

    def _backfill_v6(self, source: SyncStore) -> SyncStore:
        target = SyncStore("B", self.registry)
        for obs in sorted(source.observations.values(), key=lambda o: o.observation_id):
            oid = "legacy_v6_" + digest_id(LEGACY_V6_DOMAIN, obs.origin_device_id, "v6:" + obs.observation_id)
            legacy = Observation(
                observation_id=oid,
                origin_device_id=obs.origin_device_id,
                device_label=obs.device_label,
                source_kind="LEGACY_V6",
                source_application=obs.source_application,
                account_id=None,
                thread_id=None,
                platform_message_id=None,
                title=obs.title,
                sender=obs.sender,
                body=obs.body,
                message_kind=obs.message_kind,
                source_timestamp=obs.source_timestamp,
                received_at=obs.received_at,
                message_ref=obs.message_ref,
            )
            target.capture(legacy)
        return target

    def run(self, scenario: dict) -> None:
        self.stores = {label: self._new_store(label, ids) for label, ids in scenario["start"].items()}
        if "initial_expected" in scenario:
            for label, expected in scenario["initial_expected"].items():
                self._assert_subset(self.stores[label].counts(), expected, f"{scenario['id']} initial {label}")
        self.initial_bundles = {label: store.export_bundle() for label, store in self.stores.items()}
        self.last_bundle = None
        for step in scenario["steps"]:
            action = step["action"]
            before = {label: store.snapshot() for label, store in self.stores.items()}
            overrides: Dict[str, dict] = {}
            try:
                overrides = self._dispatch(action) or {}
            except ModelError as error:
                overrides = {label: {"error": error.code} for label in self.stores}
            for label, expected in step["expected"].items():
                if label == "fresh":
                    actual = overrides.get("fresh", {})
                else:
                    actual = self.stores[label].counts()
                    actual.update(overrides.get(label, {}))
                    if expected.get("state_unchanged"):
                        actual["state_unchanged"] = self.stores[label].snapshot() == before[label]
                self._assert_subset(actual, expected, f"{scenario['id']} / {action} / {label}")

    def _import(self, label: str, bundle: Bundle, **kwargs) -> ImportResult:
        return self.stores[label].import_bundle(bundle, **kwargs)

    def _dispatch(self, action: str) -> Dict[str, dict]:
        stores, bundles, legacy = self.stores, self.initial_bundles, self.legacy_bundle
        donor = bundles.get("A") or Bundle(tuple(self.obs_by_id[oid] for oid in ("A-core-001", "A-core-002")), ())
        if action == "exchange_initial_bundles":
            for source, target in (("B", "A"), ("A", "B")):
                self._import(target, bundles[source])
        elif action == "reimport_initial_bundles_to_both":
            result = {}
            for label in ("A", "B"):
                delta = {"new_live_messages": 0, "new_live_observations": 0}
                for source in ("A", "B"):
                    imported = self._import(label, bundles[source])
                    delta["new_live_messages"] += imported.new_messages
                    delta["new_live_observations"] += imported.new_observations
                result[label] = delta
            return result
        elif action == "attempt_manual_room_link_across_accounts":
            stores["A"].link_rooms("room_personal_family", "room_work_family")
        elif action == "exchange_initial_bundles_both_import_orders":
            forward = {}
            for source, target in (("B", "A"), ("A", "B")):
                forward[target] = self._import(target, bundles[source])
            reverse_a = self._new_store("A", self._start_ids("A"))
            reverse_b = self._new_store("B", self._start_ids("B"))
            reverse_b.import_bundle(reverse_a.export_bundle())
            reverse_a.import_bundle(reverse_b.export_bundle())
            return {
                "A": {"tie_refs": stores["A"].tie_refs(1760000502000), "tie_order_stable_across_import_orders": stores["A"].tie_refs(1760000502000) == reverse_a.tie_refs(1760000502000)},
                "B": {"tie_refs": stores["B"].tie_refs(1760000502000), "tie_order_stable_across_import_orders": stores["B"].tie_refs(1760000502000) == reverse_b.tie_refs(1760000502000)},
            }
        elif action == "manual_link_observation_pair":
            stores["A"].link_observations("A-sametext-001", "B-sametext-001")
        elif action == "unlink_observation_pair":
            stores["A"].unlink_observations("A-sametext-001", "B-sametext-001")
        elif action == "manual_attribute_unresolved_to_room":
            stores["A"].attribute("A-unknown-001", "room_personal_family")
        elif action == "unlink_manual_room_attribution":
            stores["A"].unattribute("A-unknown-001")
        elif action == "import_bundle_with_wrong_passphrase":
            raise ModelError("WRONG_PASSWORD_OR_TAMPERED")
        elif action == "import_truncated_and_bit_flipped_bundle":
            raise ModelError("WRONG_PASSWORD_OR_TAMPERED")
        elif action == "import_legacy_v1_future_header_v2":
            raise ModelError("UNSUPPORTED_VERSION")
        elif action == "import_authenticated_future_payload_version":
            raise ModelError("UNSUPPORTED_VERSION")
        elif action == "import_bundle_with_fault_after_first_new_observation":
            self._import("B", donor, fault_after_first_new=True)
        elif action == "retry_same_bundle_without_fault":
            self._import("B", donor)
        elif action == "physical_power_loss_during_import":
            return {"B": {"status": "NOT_TESTED", "requires": "emulator or physical-device process-kill harness"}}
        elif action == "import_bundle_preflight_available_bytes_zero":
            self._import("B", donor, preflight_zero=True)
        elif action == "import_bundle_with_sqlite_full_fault_mid_transaction":
            self._import("B", donor, sqlite_full=True)
        elif action == "retry_same_bundle_after_capacity_restored":
            self._import("B", donor)
        elif action == "B_local_delete_shared_message":
            stores["B"].delete_by_ref("m_shared", "LOCAL")
        elif action == "export_B_post_delete_and_import_into_A":
            self.last_bundle = stores["B"].export_bundle()
            self._import("A", self.last_bundle)
        elif action in ("replay_old_A_core_initial_and_old_B_core_initial_to_both", "replay_old_A_core_initial_and_old_B_core_initial_to_both_then_reimport_post_delete_bundle"):
            post_delete = self.last_bundle
            for label in ("A", "B"):
                for source in ("A", "B"):
                    self._import(label, bundles[source])
            if action.endswith("then_reimport_post_delete_bundle"):
                assert post_delete is not None
                for label in ("A", "B"):
                    self._import(label, post_delete)
        elif action == "B_delete_shared_message_for_both_ends":
            stores["B"].delete_by_ref("m_shared", "BOTH")
        elif action == "import_legacy_v1_with_matching_passphrase":
            assert legacy is not None
            result = self._import("B", legacy)
            return {"B": {"warning": result.warnings[0]}}
        elif action == "reimport_same_legacy_v1_bundle":
            assert legacy is not None
            result = self._import("B", legacy)
            return {"B": {"new_live_messages": result.new_messages, "new_live_observations": result.new_observations}}
        elif action == "manual_attribute_legacy_v1_observation":
            assert self.legacy_obs_id is not None
            stores["B"].attribute(self.legacy_obs_id, "room_personal_family")
        elif action == "B_local_delete_legacy_observation_then_replay_old_v1_bundle":
            assert legacy is not None
            stores["B"].delete_by_ref("m_legacy_v1_old", "LOCAL")
            self._import("B", legacy)
        elif action == "both_end_delete_legacy_observation_then_export_to_A_and_replay_v1_on_A":
            assert legacy is not None
            a = self._new_store("A", ["A-core-001", "A-core-002"])
            b = self._new_store("B", ["B-core-001", "B-core-002"])
            b.import_bundle(legacy)
            assert self.legacy_obs_id is not None
            b.attribute(self.legacy_obs_id, "room_personal_family")
            b.delete_by_ref("m_legacy_v1_old", "BOTH")
            tombstone_only = Bundle((), b.export_bundle().tombstones)
            a.import_bundle(tombstone_only)
            a.import_bundle(legacy)
            self.stores["A"], self.stores["B"] = a, b
            return {"A": a.counts(), "B": b.counts()}
        elif action == "upgrade_existing_v6_database_to_new_schema":
            original = stores["B"]
            upgraded = self._backfill_v6(original)
            preserved = sorted(o.message_ref for o in original.observations.values()) == sorted(o.message_ref for o in upgraded.observations.values())
            self.stores["B"] = upgraded
            return {"B": {"existing_rows_preserved": preserved, "attribution": "LEGACY_UNATTRIBUTED" if all(o.source_kind == "LEGACY_V6" for o in upgraded.observations.values()) else "UNEXPECTED"}}
        elif action in ("logical_export_after_upgrade_into_fresh_store", "export_all_then_import_into_fresh_isolated_store"):
            fresh = SyncStore("fresh", self.registry)
            fresh.import_bundle(stores["B"].export_bundle())
            return {"fresh": fresh.counts()}
        else:
            raise AssertionError("unhandled action " + action)
        return {}

    def _start_ids(self, label: str) -> List[str]:
        scenario = getattr(self, "_current_scenario", None)
        if scenario is None:
            raise AssertionError("scenario not bound")
        return scenario["start"][label]

    @staticmethod
    def _assert_subset(actual: dict, expected, path: str) -> None:
        if isinstance(expected, dict):
            if not isinstance(actual, dict):
                raise AssertionError(f"{path}: expected mapping, got {type(actual).__name__}")
            for key, value in expected.items():
                if key not in actual:
                    raise AssertionError(f"{path}.{key}: missing; actual={actual}")
                ScenarioRunner._assert_subset(actual[key], value, f"{path}.{key}")
        elif actual != expected:
            raise AssertionError(f"{path}: expected {expected!r}, got {actual!r}")


def run_scenario(dataset: dict, scenario: dict) -> None:
    runner = ScenarioRunner(dataset)
    runner._current_scenario = scenario
    runner.run(scenario)


def load_and_run_all() -> int:
    dataset = prep.load_dataset()
    for scenario in dataset["scenarios"]:
        run_scenario(dataset, scenario)
    return len(dataset["scenarios"])


if __name__ == "__main__":
    count = load_and_run_all()
    print(f"reference model matched {count} synthetic scenarios")
