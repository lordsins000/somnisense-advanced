"""Comprehensive tests for the protected internal simulator HTTP service (port 8091)."""

from __future__ import annotations

import base64
import hashlib
import json
import logging
import os
import struct
import subprocess
import sys
import uuid
from datetime import datetime, timezone
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from somnisense_sim.clock import ManualClock
from somnisense_sim_service.config import SimulatorServiceSettings
from somnisense_sim_service.main import create_app

_TOKEN = "test-sim-internal-secret-token-8091"


def _make_wav_bytes(sample_rate_hz: int = 4000, duration_s: int = 10) -> tuple[bytes, bytes]:
    n_frames = sample_rate_hz * duration_s
    pcm = struct.pack(f"<{n_frames}h", *[(i % 1000) - 500 for i in range(n_frames)])
    fmt = struct.pack("<HHIIHH", 1, 1, sample_rate_hz, sample_rate_hz * 2, 2, 16)
    body = b"fmt " + struct.pack("<I", len(fmt)) + fmt + b"data" + struct.pack("<I", len(pcm)) + pcm
    wav = b"RIFF" + struct.pack("<I", 4 + len(body)) + b"WAVE" + body
    return wav, pcm


def _make_csv_bytes(duration_s: int = 10) -> bytes:
    lines = ["t_rel_s,spo2\n"]
    for s in range(duration_s):
        val = "-" if s == 4 else f"{98.0 - 0.2 * s:.1f}"
        lines.append(f"{float(s)},{val}\n")
    return "".join(lines).encode("utf-8")


def _headers(token: str = _TOKEN) -> dict[str, str]:
    return {"X-Internal-Service-Token": token}


def _setup_session_files(root: Path, session_id: uuid.UUID) -> tuple[str, str, bytes, str, str]:
    wav_key = f"sessions/{session_id}/streams/audio_RAW_AUDIO_WAV"
    csv_key = f"sessions/{session_id}/streams/spo2_SPO2_1HZ_CSV"
    wav_path = root / wav_key
    csv_path = root / csv_key
    wav_path.parent.mkdir(parents=True, exist_ok=True)
    wav_bytes, pcm_bytes = _make_wav_bytes(4000, 10)
    csv_bytes = _make_csv_bytes(10)
    wav_path.write_bytes(wav_bytes)
    csv_path.write_bytes(csv_bytes)
    return (
        wav_key,
        hashlib.sha256(wav_bytes).hexdigest(),
        pcm_bytes,
        csv_key,
        hashlib.sha256(csv_bytes).hexdigest(),
    )


def test_startup_validation_fails_closed() -> None:
    with pytest.raises(RuntimeError, match="SOMNISENSE_SIMULATOR_SERVICE_TOKEN"):
        SimulatorServiceSettings(simulator_service_token="too-short").validate_startup()
    with pytest.raises(RuntimeError, match="allow_symlinks"):
        SimulatorServiceSettings(simulator_service_token=_TOKEN, allow_symlinks=True).validate_startup()
    with pytest.raises(RuntimeError, match="loopback"):
        SimulatorServiceSettings(simulator_service_token=_TOKEN, simulator_host="0.0.0.0").validate_startup()


def test_auth_health_and_inspect_validation(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, _, csv_key, csv_sha = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN)
    app = create_app(settings)

    with TestClient(app) as client:
        # Missing or invalid token rejected with 401
        assert client.get("/internal/v1/health").status_code == 401
        assert client.get("/internal/v1/health", headers=_headers("wrong-token-value-12345")).status_code == 401

        h = client.get("/internal/v1/health", headers=_headers())
        assert h.status_code == 200
        hb = h.json()
        assert hb["status"] == "UP"
        assert hb["contract_enforcement"] == "CONTRACT_A_RETROSPECTIVE"
        assert str(tmp_path) not in h.text
        assert _TOKEN not in h.text

        # Valid inspect succeeds
        inspect_req = {
            "session_id": str(sid),
            "provenance": "SYNTHETIC_FIXTURE",
            "sync_contract": "CONTRACT_A_RETROSPECTIVE",
            "sync_slope": 1.0,
            "sync_intercept_s": 0.0,
            "duration_seconds": 10.0,
            "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
            "spo2": {"storage_key": csv_key, "sha256_hex": csv_sha},
        }
        r = client.post("/internal/v1/inspect", headers=_headers(), json=inspect_req)
        assert r.status_code == 200, r.text
        assert r.json()["wav"]["duration_s"] == pytest.approx(10.0)
        assert r.json()["csv"]["missing_spo2_count"] == 1

        # Prohibited contract rejected
        bad_sync = {**inspect_req, "sync_contract": "CONTRACT_B_STREAMING"}
        assert client.post("/internal/v1/inspect", headers=_headers(), json=bad_sync).status_code == 400
        bad_sync2 = {**inspect_req, "sync_contract": "UNSYNCHRONIZED"}
        assert client.post("/internal/v1/inspect", headers=_headers(), json=bad_sync2).status_code == 400

        # Traversal & checksum mismatch rejected cleanly without leaking paths
        bad_key = {**inspect_req, "audio": {"storage_key": "../outside.wav", "sha256_hex": wav_sha}}
        r_key = client.post("/internal/v1/inspect", headers=_headers(), json=bad_key)
        assert r_key.status_code == 400
        assert str(tmp_path) not in r_key.text

        bad_sha = {**inspect_req, "audio": {"storage_key": wav_key, "sha256_hex": "0" * 64}}
        assert client.post("/internal/v1/inspect", headers=_headers(), json=bad_sha).status_code == 409

        # Timeline alignment failure (duration shorter than CSV last timestamp)
        bad_dur = {**inspect_req, "duration_seconds": 5.0}
        assert client.post("/internal/v1/inspect", headers=_headers(), json=bad_dur).status_code == 400


def test_request_id_and_telemetry_privacy(tmp_path: Path, caplog) -> None:
    from somnisense_sim_service.main import _log_event

    app = create_app(SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN))
    with caplog.at_level(logging.INFO, logger="somnisense_sim_service"):
        with TestClient(app) as client:
            valid_id = "123e4567-e89b-12d3-a456-426614174000"
            for supplied in (valid_id, "bad id", "req-123", "x" * 65):
                response = client.get("/internal/v1/health?actor_subject=ACTOR_SENTINEL&playback_id=PLAYBACK_SENTINEL",
                                      headers={**_headers(), "X-Request-ID": supplied})
                assert response.status_code == 200
                assert (response.headers["X-Request-ID"] == supplied) == (supplied == valid_id)
            _log_event("req-safe", "sim_playback_init", session_id="SESSION_SENTINEL",
                       actor_subject="ACTOR_SENTINEL", playback_id="PLAYBACK_SENTINEL",
                       token="TOKEN_SENTINEL", payload="PATIENT_SENTINEL")
    rendered = "\n".join(record.getMessage() for record in caplog.records)
    for sentinel in ("SESSION_SENTINEL", "ACTOR_SENTINEL", "PLAYBACK_SENTINEL", "TOKEN_SENTINEL", "PATIENT_SENTINEL"):
        assert sentinel not in rendered
    telemetry = [json.loads(line) for line in rendered.splitlines() if line.startswith("{")]
    assert telemetry
    assert all(set(item) == {"service", "event", "correlation_id", "outcome", "error_code", "error_type", "duration_ms"}
               for item in telemetry)


def test_simulator_main_disables_uvicorn_access_logs(monkeypatch) -> None:
    import uvicorn
    import somnisense_sim_service.main as sim_main

    settings = SimulatorServiceSettings(simulator_service_token=_TOKEN)
    monkeypatch.setattr(sim_main, "get_simulator_settings", lambda: settings)
    captured = {}
    monkeypatch.setattr(uvicorn, "run", lambda app, **kwargs: captured.update(kwargs))
    sim_main.main()
    assert captured["access_log"] is False


def test_simulator_lifespan_disables_uvicorn_access_logger(tmp_path: Path, monkeypatch) -> None:
    access_logger = logging.getLogger("uvicorn.access")
    monkeypatch.setattr(access_logger, "disabled", False)
    app = create_app(SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN))
    with TestClient(app):
        assert access_logger.disabled is True


def test_metrics_report_bounded_simulator_capacity(tmp_path: Path) -> None:
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN, simulator_max_slots=3)
    with TestClient(create_app(settings)) as client:
        assert client.get("/internal/v1/metrics").status_code == 401
        assert client.get("/internal/v1/liveness", headers=_headers()).json() == {"status": "UP"}
        assert client.get("/internal/v1/readiness", headers=_headers()).json() == {"status": "UP"}
        client.get("/internal/v1/health", headers=_headers())
        response = client.get("/internal/v1/metrics", headers=_headers())
        assert response.status_code == 200
        body = response.json()
        assert body["playback_slots"] == {"active": 0, "capacity": 3}
        assert all(item["operation"] in {"health", "liveness", "readiness", "inspect", "playback", "metrics", "other"}
                   for item in body["requests"])


def test_playback_lifecycle_window_determinism_restart_and_tamper(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, pcm_bytes, csv_key, csv_sha = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN)

    clock = ManualClock(0.0)
    app = create_app(settings, clock_factory=lambda: clock)

    with TestClient(app) as client:
        # Unfinalized session rejected by schema
        init_payload = {
            "session_id": str(sid),
            "finalized": False,
            "finalized_at": datetime.now(timezone.utc).isoformat(),
            "provenance": "SYNTHETIC_FIXTURE",
            "sync_contract": "CONTRACT_A_RETROSPECTIVE",
            "sync_slope": 1.0,
            "sync_intercept_s": 0.0,
            "duration_seconds": 10.0,
            "speed": 1.0,
            "actor_subject": "researcher_a",
            "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
            "spo2": {"storage_key": csv_key, "sha256_hex": csv_sha},
        }
        assert client.post("/internal/v1/playbacks", headers=_headers(), json=init_payload).status_code == 422

        init_payload["finalized"] = True
        r_init = client.post("/internal/v1/playbacks", headers=_headers(), json=init_payload)
        assert r_init.status_code == 201, r_init.text
        pb = r_init.json()
        pid = pb["playback_id"]
        assert pb["state"] == "READY"
        assert pb["position_s"] == 0.0
        assert "SYNTHETIC" in pb["provenance_label"]

        # Play + clock progression + read_window
        assert client.post(
            f"/internal/v1/playbacks/{pid}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "play"},
        ).json()["state"] == "PLAYING"

        clock.advance(3.0)
        w = client.post(
            f"/internal/v1/playbacks/{pid}/window",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "window_s": 2.0},
        )
        assert w.status_code == 200, w.text
        wj = w.json()
        assert wj["position_s"] == pytest.approx(3.0)
        assert base64.b64decode(wj["audio"]["pcm16_base64"]) == pcm_bytes[3 * 4000 * 2 : 5 * 4000 * 2]
        assert [(r["timestamp_s"], r["spo2"]) for r in wj["spo2"]["rows"]] == [(3.0, 97.4), (4.0, None)]

        # Cross-actor access rejected (403)
        r_cross = client.get(
            f"/internal/v1/playbacks/{pid}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "other_user"},
        )
        assert r_cross.status_code == 403

        # Pause -> speed change -> resume -> seek -> invalid transition -> finalize
        assert client.post(
            f"/internal/v1/playbacks/{pid}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "pause"},
        ).json()["state"] == "PAUSED"
        clock.advance(20.0)
        assert client.get(
            f"/internal/v1/playbacks/{pid}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "researcher_a"},
        ).json()["position_s"] == pytest.approx(3.0)

        # Invalid pause while PAUSED -> 409
        assert client.post(
            f"/internal/v1/playbacks/{pid}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "pause"},
        ).status_code == 409

        # Out of range seek -> 400
        assert client.post(
            f"/internal/v1/playbacks/{pid}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "seek", "target_s": 99.0},
        ).status_code == 400

        # Window > configured max_window_seconds -> 400
        assert client.post(
            f"/internal/v1/playbacks/{pid}/window",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "window_s": 11.0},
        ).status_code == 400

        # Finalize playback engine -> terminal
        assert client.post(
            f"/internal/v1/playbacks/{pid}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "finalize"},
        ).json()["state"] == "FINALIZED"
        assert client.post(
            f"/internal/v1/playbacks/{pid}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "play"},
        ).status_code == 409

        # A changed source invalidates the volatile slot after returning the integrity error.
        csv_path = tmp_path / csv_key
        csv_path.write_bytes(b"t_rel_s,spo2\n0.0,99.0\n")
        r_tampered = client.post(
            f"/internal/v1/playbacks/{pid}/window",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "window_s": 1.0, "include_audio": False, "include_spo2": True},
        )
        assert r_tampered.status_code == 409
        assert r_tampered.json()["error_code"] == "SOURCE_ASSET_CHANGED"
        assert app.state.registry.active_count() == 0
        assert client.get(
            f"/internal/v1/playbacks/{pid}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "researcher_a"},
        ).status_code == 404
        csv_path.write_bytes(_make_csv_bytes(10))
        active_before_restart = client.post("/internal/v1/playbacks", headers=_headers(), json=init_payload)
        assert active_before_restart.status_code == 201
        restart_playback_id = active_before_restart.json()["playback_id"]
        assert client.post(
            f"/internal/v1/playbacks/{restart_playback_id}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "play"},
        ).status_code == 200

    # Fresh app instance simulates service restart: previous playback_id must NOT magically resume.
    # Active simulator state is volatile and requires explicit reinitialization.
    restarted_app = create_app(settings, clock_factory=lambda: clock)
    with TestClient(restarted_app) as restarted_client:
        r_lost = restarted_client.get(
            f"/internal/v1/playbacks/{restart_playback_id}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "researcher_a"},
        )
        assert r_lost.status_code == 404
        assert r_lost.json()["error_code"] == "PLAYBACK_INSTANCE_NOT_FOUND"
        r_reinitialized = restarted_client.post("/internal/v1/playbacks", headers=_headers(), json=init_payload)
        assert r_reinitialized.status_code == 201
        assert r_reinitialized.json()["playback_id"] != restart_playback_id


def test_missing_source_invalidates_playback_slot(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, _, _, _ = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN)
    app = create_app(settings)
    payload = {
        "session_id": str(sid),
        "finalized": True,
        "finalized_at": datetime.now(timezone.utc).isoformat(),
        "provenance": "REAL_RECORDING",
        "sync_contract": "CONTRACT_A_RETROSPECTIVE",
        "duration_seconds": 10.0,
        "actor_subject": "researcher_a",
        "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
    }

    with TestClient(app) as client:
        created = client.post("/internal/v1/playbacks", headers=_headers(), json=payload)
        assert created.status_code == 201
        playback_id = created.json()["playback_id"]
        (tmp_path / wav_key).unlink()

        failed_read = client.post(
            f"/internal/v1/playbacks/{playback_id}/window",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "window_s": 1.0},
        )
        assert failed_read.status_code == 404
        assert failed_read.json()["error_code"] == "SOURCE_ASSET_MISSING"
        assert app.state.registry.active_count() == 0
        assert client.get(
            f"/internal/v1/playbacks/{playback_id}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "researcher_a"},
        ).status_code == 404


def test_ttl_expiration_reclaims_playback_slot(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, _, _, _ = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN, simulator_slot_ttl_seconds=30)
    app = create_app(settings)
    payload = {
        "session_id": str(sid),
        "finalized": True,
        "finalized_at": datetime.now(timezone.utc).isoformat(),
        "provenance": "REAL_RECORDING",
        "sync_contract": "CONTRACT_A_RETROSPECTIVE",
        "duration_seconds": 10.0,
        "actor_subject": "researcher_a",
        "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
    }

    with TestClient(app) as client:
        created = client.post("/internal/v1/playbacks", headers=_headers(), json=payload)
        assert created.status_code == 201
        playback_id = created.json()["playback_id"]
        registry = app.state.registry
        slot = registry._slots[(uuid.UUID(playback_id), sid)]
        slot.last_accessed_m -= settings.simulator_slot_ttl_seconds + 1

        expired = client.get(
            f"/internal/v1/playbacks/{playback_id}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "researcher_a"},
        )
        assert expired.status_code == 404
        assert expired.json()["error_code"] == "PLAYBACK_INSTANCE_EXPIRED"
        assert registry.active_count() == 0


def test_shutdown_clears_active_playback_and_releases_source_files(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, _, _, _ = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN)
    app = create_app(settings)
    payload = {
        "session_id": str(sid),
        "finalized": True,
        "finalized_at": datetime.now(timezone.utc).isoformat(),
        "provenance": "REAL_RECORDING",
        "sync_contract": "CONTRACT_A_RETROSPECTIVE",
        "duration_seconds": 10.0,
        "actor_subject": "researcher_a",
        "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
    }

    with TestClient(app) as client:
        created = client.post("/internal/v1/playbacks", headers=_headers(), json=payload)
        assert created.status_code == 201
        playback_id = created.json()["playback_id"]
        assert app.state.registry.active_count() == 1
        assert client.post(
            f"/internal/v1/playbacks/{playback_id}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "play"},
        ).status_code == 200

    assert app.state.registry.active_count() == 0
    # Sources are opened per read and no descriptor survives shutdown.
    (tmp_path / wav_key).unlink()


def test_capacity_limit_and_zero_ml_imports(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, _, _, _ = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(
        storage_root=tmp_path,
        simulator_service_token=_TOKEN,
        simulator_max_slots=1,
    )
    app = create_app(settings)
    base_req = {
        "session_id": str(sid),
        "finalized": True,
        "finalized_at": datetime.now(timezone.utc).isoformat(),
        "provenance": "REAL_RECORDING",
        "sync_contract": "CONTRACT_A_RETROSPECTIVE",
        "duration_seconds": 10.0,
        "actor_subject": "researcher_a",
        "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
    }
    with TestClient(app) as client:
        pid1 = client.post("/internal/v1/playbacks", headers=_headers(), json=base_req).json()["playback_id"]
        assert client.post(
            f"/internal/v1/playbacks/{pid1}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "play"},
        ).status_code == 200
        # Slot 1 is PLAYING and max_slots=1 -> second init fails closed with 503
        assert client.post("/internal/v1/playbacks", headers=_headers(), json=base_req).status_code == 503
        assert client.delete(
            f"/internal/v1/playbacks/{pid1}",
            headers=_headers(),
            params={"session_id": str(sid), "actor_subject": "researcher_a"},
        ).status_code == 204
        assert client.post("/internal/v1/playbacks", headers=_headers(), json=base_req).status_code == 201

    # End-of-recording PLAYING slot refreshes to PAUSED during eviction and can be evicted
    clk = ManualClock(0.0)
    per_actor_settings = SimulatorServiceSettings(
        storage_root=tmp_path,
        simulator_service_token=_TOKEN,
        simulator_max_slots=4,
        simulator_max_slots_per_actor=1,
    )
    app2 = create_app(per_actor_settings, clock_factory=lambda: clk)
    with TestClient(app2) as client2:
        p1 = client2.post("/internal/v1/playbacks", headers=_headers(), json=base_req).json()["playback_id"]
        assert client2.post(
            f"/internal/v1/playbacks/{p1}/control",
            headers=_headers(),
            json={"session_id": str(sid), "actor_subject": "researcher_a", "action": "play"},
        ).status_code == 200
        # Still actively PLAYING -> actor cap blocks second slot
        r_cap = client2.post("/internal/v1/playbacks", headers=_headers(), json=base_req)
        assert r_cap.status_code == 503
        assert r_cap.json()["error_code"] == "SIMULATOR_ACTOR_CAPACITY_REACHED"
        # Advance clock past duration without polling -> slot transitions to PAUSED & is evictable
        clk.advance(15.0)
        assert client2.post("/internal/v1/playbacks", headers=_headers(), json=base_req).status_code == 201

    repo = Path(__file__).resolve().parents[2]
    env = dict(os.environ)
    env["PYTHONPATH"] = os.pathsep.join([str(repo / "simulator_service"), str(repo / "simulator")])
    proc = subprocess.run(
        [
            sys.executable,
            "-c",
            "import sys, somnisense_sim_service.main; "
            "bad=[m for m in ('torch','tensorflow','numpy','scipy','somnisense_inference') if m in sys.modules]; "
            "assert not bad, bad",
        ],
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, proc.stderr or proc.stdout


def test_portable_storage_root_defaults_and_blank_rejection(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    repo_root = Path(__file__).resolve().parents[2]
    monkeypatch.chdir(tmp_path)
    defaults = SimulatorServiceSettings(simulator_service_token=_TOKEN)
    assert "SOMNISENSE_ADVANCED_DATA" not in str(defaults.storage_root)
    assert defaults.storage_root == (repo_root / "data" / "app_storage").resolve()

    rel_override = SimulatorServiceSettings(
        storage_root="./data/app_storage",
        simulator_service_token=_TOKEN,
    )
    assert rel_override.storage_root == (repo_root / "data" / "app_storage").resolve()

    overridden = SimulatorServiceSettings(
        storage_root=(tmp_path / "sim_storage").as_posix(),
        simulator_service_token=_TOKEN,
    )
    assert overridden.storage_root == tmp_path / "sim_storage"

    with pytest.raises(ValueError):
        SimulatorServiceSettings(storage_root="   ", simulator_service_token=_TOKEN)


def test_c03_actor_subject_255_length_alignment_and_url_encoding(tmp_path: Path) -> None:
    import urllib.parse

    sid = uuid.uuid4()
    wav_key, wav_sha, _, csv_key, csv_sha = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN)
    app = create_app(settings)
    with TestClient(app) as client:
        for actor in ["a" * 128, "b" * 129, "c" * 255, "rev+one@example.org"]:
            r_init = client.post(
                "/internal/v1/playbacks",
                headers=_headers(),
                json={
                    "session_id": str(sid),
                    "finalized": True,
                    "finalized_at": datetime.now(timezone.utc).isoformat(),
                    "provenance": "REAL_RECORDING",
                    "sync_contract": "CONTRACT_A_RETROSPECTIVE",
                    "duration_seconds": 10.0,
                    "actor_subject": actor,
                    "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
                    "spo2": {"storage_key": csv_key, "sha256_hex": csv_sha},
                },
            )
            assert r_init.status_code == 201, actor
            pid = r_init.json()["playback_id"]

            encoded_actor = urllib.parse.quote(actor, safe="")
            r_get = client.get(
                f"/internal/v1/playbacks/{pid}?session_id={sid}&actor_subject={encoded_actor}",
                headers=_headers(),
            )
            assert r_get.status_code == 200

            r_ctrl = client.post(
                f"/internal/v1/playbacks/{pid}/control",
                headers=_headers(),
                json={"session_id": str(sid), "actor_subject": actor, "action": "play"},
            )
            assert r_ctrl.status_code == 200
            r_pause = client.post(
                f"/internal/v1/playbacks/{pid}/control",
                headers=_headers(),
                json={"session_id": str(sid), "actor_subject": actor, "action": "pause"},
            )
            assert r_pause.status_code == 200

            r_win = client.post(
                f"/internal/v1/playbacks/{pid}/window",
                headers=_headers(),
                json={"session_id": str(sid), "actor_subject": actor, "window_s": 1.0, "start_s": 0.0},
            )
            assert r_win.status_code == 200

            r_del = client.delete(
                f"/internal/v1/playbacks/{pid}?session_id={sid}&actor_subject={encoded_actor}",
                headers=_headers(),
            )
            assert r_del.status_code == 204

        for bad_actor in ["", "   ", "d" * 256]:
            r_bad_init = client.post(
                "/internal/v1/playbacks",
                headers=_headers(),
                json={
                    "session_id": str(sid),
                    "finalized": True,
                    "finalized_at": datetime.now(timezone.utc).isoformat(),
                    "provenance": "REAL_RECORDING",
                    "sync_contract": "CONTRACT_A_RETROSPECTIVE",
                    "duration_seconds": 10.0,
                    "actor_subject": bad_actor,
                    "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
                    "spo2": {"storage_key": csv_key, "sha256_hex": csv_sha},
                },
            )
            assert r_bad_init.status_code == 422

        pid_dummy = uuid.uuid4()
        assert client.get(
            f"/internal/v1/playbacks/{pid_dummy}?session_id={sid}&actor_subject={'d' * 256}",
            headers=_headers(),
        ).status_code == 422
        assert client.get(
            f"/internal/v1/playbacks/{pid_dummy}?session_id={sid}&actor_subject=%20%20%20",
            headers=_headers(),
        ).status_code == 422


def test_affine_sync_bounds_enforced_at_inspect_and_init(tmp_path: Path) -> None:
    sid = uuid.uuid4()
    wav_key, wav_sha, _, csv_key, csv_sha = _setup_session_files(tmp_path, sid)
    settings = SimulatorServiceSettings(storage_root=tmp_path, simulator_service_token=_TOKEN)
    app = create_app(settings)

    base = {
        "session_id": str(sid),
        "provenance": "SYNTHETIC_FIXTURE",
        "sync_contract": "CONTRACT_A_RETROSPECTIVE",
        "duration_seconds": 10.0,
        "audio": {"storage_key": wav_key, "sha256_hex": wav_sha},
        "spo2": {"storage_key": csv_key, "sha256_hex": csv_sha},
    }
    with TestClient(app) as client:
        for bad_slope in [0.0, 0.05, 10.05]:
            r = client.post(
                "/internal/v1/inspect",
                headers=_headers(),
                json={**base, "sync_slope": bad_slope, "sync_intercept_s": 0.0},
            )
            assert r.status_code == 400
            assert r.json()["error_code"] == "INVALID_SYNC_PARAMS"

        for bad_intercept in [-172_800.1, 172_800.1]:
            r = client.post(
                "/internal/v1/playbacks",
                headers=_headers(),
                json={
                    **base,
                    "finalized": True,
                    "finalized_at": datetime.now(timezone.utc).isoformat(),
                    "actor_subject": "researcher_bounds",
                    "sync_slope": 1.0,
                    "sync_intercept_s": bad_intercept,
                },
            )
            assert r.status_code == 400
            assert r.json()["error_code"] == "INVALID_SYNC_PARAMS"
