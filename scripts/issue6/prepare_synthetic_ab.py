#!/usr/bin/env python3
"""Validate the synthetic A/B fixture and build legacy V1 replay packages.

The dataset is deliberately independent of the new exchange format. This tool
only uses the already-shipped PICBOX01 container and V1 contract to produce
old-package replay fixtures. All output is synthetic and belongs under out/.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
DHC_ROOT = REPO_ROOT / "integrations" / "dhc"
if str(DHC_ROOT) not in sys.path:
    sys.path.insert(0, str(DHC_ROOT))

from protocol import contract, crypto  # noqa: E402

DEFAULT_DATASET = (
    REPO_ROOT
    / "docs"
    / "verification"
    / "issue6"
    / "synthetic-ab"
    / "dataset.json"
)
DEFAULT_OUT = REPO_ROOT / "out" / "issue6-synthetic-ab"


class FixtureError(ValueError):
    """The fixture itself is inconsistent; no product code is involved."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise FixtureError(message)


def _is_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def load_dataset(path: Path = DEFAULT_DATASET) -> dict[str, Any]:
    raw = path.read_bytes()
    try:
        data = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise FixtureError(f"dataset is not valid UTF-8 JSON: {exc}") from exc
    _require(isinstance(data, dict), "dataset root must be an object")
    return data


def sha256_hex(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def legacy_conversation_id(room: dict[str, Any]) -> str:
    """Match ConversationIdentity.key, which the V1 Android exporter used."""
    return "\x00".join(
        [
            room["source_application"],
            room["thread_id"] or room["thread_title"],
            room["thread_title"],
        ]
    )


def validate_dataset(dataset: dict[str, Any]) -> dict[str, Any]:
    _require(dataset.get("synthetic_only") is True, "synthetic_only must be true")
    devices = dataset.get("devices")
    _require(isinstance(devices, dict) and set(devices) == {"A", "B"}, "devices must be A and B")
    for name, device in devices.items():
        _require(isinstance(device.get("device_id"), str) and device["device_id"], f"{name} device_id")
        _require(
            isinstance(device.get("passphrase"), str)
            and "SYNTHETIC-ONLY" in device["passphrase"],
            f"{name} passphrase must be explicitly synthetic",
        )

    accounts = {}
    for account in dataset.get("accounts", []):
        account_id = account["account_id"]
        _require(account_id not in accounts, f"duplicate account {account_id}")
        accounts[account_id] = account

    rooms = {}
    for room in dataset.get("rooms", []):
        room_ref = room["room_ref"]
        _require(room_ref not in rooms, f"duplicate room {room_ref}")
        _require(room.get("account_id") in accounts, f"{room_ref} has unknown account")
        _require(
            accounts[room["account_id"]]["source_application"] == room["source_application"],
            f"{room_ref} source application differs from its account",
        )
        _require(room.get("thread_title", "").startswith("[SYNTH]"), f"{room_ref} title is not synthetic")
        rooms[room_ref] = room

    observations = {}
    by_message_ref: dict[str, list[dict[str, Any]]] = {}
    platform_ids: dict[tuple[str, str, str], str] = {}
    for obs in dataset.get("observations", []):
        obs_id = obs["observation_id"]
        _require(obs_id not in observations, f"duplicate observation {obs_id}")
        _require(obs.get("device") in devices, f"{obs_id} has unknown device")
        _require(isinstance(obs.get("message_ref"), str) and obs["message_ref"], f"{obs_id} message_ref")
        _require(isinstance(obs.get("body"), str) and obs["body"].startswith("[SYNTH"), f"{obs_id} body is not synthetic")
        _require(isinstance(obs.get("sender"), str) and obs["sender"].startswith("[SYNTH"), f"{obs_id} sender is not synthetic")
        _require(_is_int(obs.get("received_at")), f"{obs_id} received_at must be an integer")
        _require(
            obs.get("source_timestamp") is None or _is_int(obs["source_timestamp"]),
            f"{obs_id} source_timestamp must be an integer or null",
        )
        if obs.get("room_ref") is not None:
            _require(obs["room_ref"] in rooms, f"{obs_id} has unknown room")
            _require("account_id" not in obs, f"{obs_id} must inherit account from room, not duplicate it")
        else:
            _require(obs.get("account_id") is None, f"{obs_id} without a room must have a null account")
            _require(obs.get("source_application"), f"{obs_id} needs a source application")
            _require(obs.get("thread_title", "").startswith("[SYNTH]"), f"{obs_id} title is not synthetic")
        observations[obs_id] = obs
        by_message_ref.setdefault(obs["message_ref"], []).append(obs)
        if obs.get("room_ref") is not None and obs.get("platform_message_id") is not None:
            room = rooms[obs["room_ref"]]
            scope = (room["account_id"], room["source_application"], obs["platform_message_id"])
            previous_ref = platform_ids.setdefault(scope, obs["message_ref"])
            _require(
                previous_ref == obs["message_ref"],
                f"{obs_id} reuses a platform message id for a different message_ref",
            )

    for message_ref, group in by_message_ref.items():
        has_id = [obs.get("platform_message_id") is not None for obs in group]
        _require(all(has_id) or not any(has_id), f"{message_ref} mixes identified and unidentified observations")
        if not any(has_id):
            _require(len(group) == 1, f"{message_ref} without a reliable id cannot be shared automatically")
        if any(obs.get("room_ref") is None for obs in group):
            _require(len(group) == 1, f"{message_ref} lacks account attribution and cannot be auto-grouped")
        fingerprints = set()
        for obs in group:
            if obs.get("room_ref") is None:
                scope_fields = (
                    None,
                    obs["source_application"],
                    obs.get("thread_id"),
                )
            else:
                room = rooms[obs["room_ref"]]
                scope_fields = (room["account_id"], room["source_application"], room["thread_id"])
            fingerprints.add(
                scope_fields
                + (
                    obs["platform_message_id"],
                    obs["sender"],
                    obs["body"],
                    obs["source_timestamp"],
                )
            )
        _require(len(fingerprints) == 1, f"{message_ref} observations disagree on original-message fields")

    scenario_ids = set()
    for scenario in dataset.get("scenarios", []):
        scenario_id = scenario["id"]
        _require(scenario_id not in scenario_ids, f"duplicate scenario {scenario_id}")
        scenario_ids.add(scenario_id)
        for device_name, ids in scenario.get("start", {}).items():
            _require(device_name in devices, f"{scenario_id} starts unknown device {device_name}")
            _require(len(ids) == len(set(ids)), f"{scenario_id} lists an observation twice")
            for obs_id in ids:
                _require(obs_id in observations, f"{scenario_id} starts unknown observation {obs_id}")
        expected_initial = scenario.get("initial_expected", {})
        for device_name, expected in expected_initial.items():
            local = [observations[obs_id] for obs_id in scenario.get("start", {}).get(device_name, [])]
            actual = {
                "known_rooms": len({obs.get("room_ref") for obs in local if obs.get("room_ref") is not None}),
                "live_messages": len({obs["message_ref"] for obs in local}),
                "live_observations": len(local),
                "unresolved_entries": sum(1 for obs in local if obs.get("room_ref") is None),
            }
            for key, value in actual.items():
                if key in expected:
                    _require(
                        expected[key] == value,
                        f"{scenario_id}/{device_name} initial {key}: expected {expected[key]}, fixture yields {value}",
                    )

    legacy_files = set()
    for export in dataset.get("legacy_v1_exports", []):
        relative = Path(export["file"])
        _require(not relative.is_absolute() and ".." not in relative.parts, "legacy file must stay under out/")
        relative_key = relative.as_posix()
        _require(relative_key not in legacy_files, f"duplicate legacy export file {relative}")
        legacy_files.add(relative_key)
        _require(export.get("device") in devices, f"legacy export {relative} has unknown device")
        for message in export.get("messages", []):
            _require(message.get("room_ref") in rooms, f"legacy message in {relative} has unknown room")
            _require(message.get("body", "").startswith("[SYNTH"), f"legacy message in {relative} is not synthetic")
            _require(message.get("message_kind") in contract.PRIVATE_MESSAGE_KINDS, f"legacy message in {relative} kind")
    for export in dataset.get("negative_exports", []):
        relative = Path(export["file"])
        _require(not relative.is_absolute() and ".." not in relative.parts, "negative file must stay under out/")
        _require(export.get("from_legacy_file") in legacy_files, "negative export needs a legacy source")
        _require(_is_int(export.get("header_schema_version")), "negative export needs a header schema version")

    return {
        "devices": len(devices),
        "accounts": len(accounts),
        "rooms": len(rooms),
        "observations": len(observations),
        "logical_messages": len(by_message_ref),
        "scenarios": len(scenario_ids),
        "legacy_exports": len(legacy_files),
    }


def _legacy_bundle(dataset: dict[str, Any], export: dict[str, Any]) -> tuple[contract.ExportBundle, list[dict[str, Any]]]:
    rooms = {room["room_ref"]: room for room in dataset["rooms"]}
    messages = []
    observations = []
    for item in export["messages"]:
        room = rooms[item["room_ref"]]
        conversation_id = legacy_conversation_id(room)
        message_id = contract.compute_message_id(
            conversation_id,
            room["source_application"],
            item["source_timestamp"],
            item["body"],
        )
        messages.append(
            contract.ExportedMessage(
                message_id=message_id,
                conversation_id=conversation_id,
                source_application=room["source_application"],
                message_kind=item["message_kind"],
                received_at=item["received_at"],
                source_timestamp=item["source_timestamp"],
                sender=item["sender"],
                body=item["body"],
            )
        )
        observations.append(
            {
                "observation_id": item["observation_id"],
                "message_ref": item["message_ref"],
                "legacy_message_id": message_id,
                "legacy_conversation_id": conversation_id,
                "room_ref": item["room_ref"],
            }
        )
    bundle = contract.ExportBundle(
        export_id=export["export_id"],
        source_device_id=dataset["devices"][export["device"]]["device_id"],
        export_created_at=export["export_created_at"],
        messages=messages,
    )
    return bundle, observations


def _write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)


def generate(dataset: dict[str, Any], out_dir: Path, iterations: int = crypto.DEFAULT_ITERATIONS) -> dict[str, Any]:
    summary = validate_dataset(dataset)
    _require(iterations >= crypto.MIN_ITERATIONS, "iterations below the container minimum")
    out_dir.mkdir(parents=True, exist_ok=True)
    devices = dataset["devices"]
    generated_legacy: dict[str, bytes] = {}
    manifest: dict[str, Any] = {
        "fixture_id": dataset["fixture_id"],
        "fixture_version": dataset["fixture_version"],
        "synthetic_only": True,
        "kdf_iterations": iterations,
        "dataset_sha256": sha256_hex(DEFAULT_DATASET.read_bytes()),
        "legacy_v1_exports": [],
        "negative_exports": [],
    }
    expected: dict[str, Any] = {"synthetic_only": True, "exports": {}}

    for export in dataset["legacy_v1_exports"]:
        bundle, observations = _legacy_bundle(dataset, export)
        device = export["device"]
        passphrase = devices[device]["passphrase"]
        plaintext = contract.serialize(bundle)
        container = crypto.encrypt_bundle(plaintext, passphrase, bundle.schema_version, iterations)
        _require(
            contract.serialize(contract.parse(crypto.decrypt_bundle(container, passphrase))) == plaintext,
            f"legacy export {export['file']} did not round-trip",
        )
        relative = Path(export["file"])
        generated_legacy[str(relative)] = container
        _write(out_dir / relative, container)
        stem = relative.name.removesuffix(".picbox")
        negatives = [
            (f"{stem}.truncated.picbox", "truncated", container[:-8]),
            (f"{stem}.tampered.picbox", "tampered", None),
        ]
        for filename, kind, data in negatives:
            if data is None:
                changed = bytearray(container)
                changed[-20] ^= 0x01
                data = bytes(changed)
            neg_relative = relative.parent / filename
            _write(out_dir / neg_relative, data)
            manifest["negative_exports"].append(
                {
                    "file": str(neg_relative).replace("\\", "/"),
                    "kind": kind,
                    "source": export["file"],
                    "sha256": sha256_hex(data),
                    "bytes": len(data),
                    "expected_error": "WRONG_PASSWORD_OR_TAMPERED",
                }
            )
        manifest["legacy_v1_exports"].append(
            {
                "file": export["file"],
                "sha256": sha256_hex(container),
                "bytes": len(container),
                "device": device,
                "source_device_id": bundle.source_device_id,
                "export_id": bundle.export_id,
                "schema_version": bundle.schema_version,
                "passphrase_source": f"devices.{device}.passphrase",
                "observations": observations,
            }
        )
        expected["exports"][export["file"]] = {
            "bundle": bundle.to_dict(),
            "observations": observations,
        }

    legacy_by_file = {export["file"]: export for export in dataset["legacy_v1_exports"]}
    for export in dataset.get("negative_exports", []):
        source_export = legacy_by_file[export["from_legacy_file"]]
        bundle, _ = _legacy_bundle(dataset, source_export)
        device = source_export["device"]
        passphrase = devices[device]["passphrase"]
        version = export["header_schema_version"]
        _require(version != bundle.schema_version, "future-header fixture must use a different schema version")
        container = crypto.encrypt_bundle(contract.serialize(bundle), passphrase, version, iterations)
        relative = Path(export["file"])
        _write(out_dir / relative, container)
        manifest["negative_exports"].append(
            {
                "file": export["file"],
                "kind": "unsupported_header_version",
                "source": export["from_legacy_file"],
                "header_schema_version": version,
                "sha256": sha256_hex(container),
                "bytes": len(container),
                "expected_error": "UNSUPPORTED_VERSION",
            }
        )

    _write(out_dir / "legacy-v1-expected.json", (json.dumps(expected, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    _write(out_dir / "manifest.json", (json.dumps(manifest, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8"))
    return {
        **summary,
        "out_dir": str(out_dir),
        "manifest": manifest,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dataset", type=Path, default=DEFAULT_DATASET)
    parser.add_argument("--out", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--iterations", type=int, default=crypto.DEFAULT_ITERATIONS)
    parser.add_argument("--check-only", action="store_true")
    args = parser.parse_args(argv)
    dataset = load_dataset(args.dataset)
    if args.check_only:
        summary = validate_dataset(dataset)
        print(json.dumps({"validated": True, **summary}, sort_keys=True))
        return 0
    result = generate(dataset, args.out, args.iterations)
    print(
        json.dumps(
            {
                "validated": True,
                "out_dir": result["out_dir"],
                "legacy_v1_exports": len(result["manifest"]["legacy_v1_exports"]),
                "negative_exports": len(result["manifest"]["negative_exports"]),
                "scenarios": result["scenarios"],
                "observations": result["observations"],
            },
            sort_keys=True,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
