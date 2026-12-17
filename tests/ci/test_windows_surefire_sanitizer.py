from __future__ import annotations

import json
import os
from pathlib import Path
import shutil
import subprocess
import xml.etree.ElementTree as ET

import pytest


def _require_powershell() -> str:
    shell = shutil.which("pwsh") or shutil.which("powershell")
    if shell is None:
        pytest.fail("PowerShell/pwsh must be installed to execute sanitize-windows-surefire.ps1")
    return shell


def _run_sanitizer(
    in_dir: Path,
    out_dir: Path,
    runner_temp: str,
    *,
    max_file_bytes: int | None = None,
) -> subprocess.CompletedProcess[str]:
    shell = _require_powershell()
    repo_root = Path(__file__).resolve().parents[2]
    script = repo_root / ".github" / "scripts" / "sanitize-windows-surefire.ps1"
    assert script.is_file(), f"Missing script: {script}"

    env = dict(os.environ)
    env["RUNNER_TEMP"] = runner_temp

    cmd = [
        shell,
        "-NoProfile",
        "-ExecutionPolicy",
        "Bypass",
        "-File",
        str(script),
        "-InputDir",
        str(in_dir),
        "-OutputDir",
        str(out_dir),
        "-ReportFilter",
        "TEST-*-phase2-windows.xml",
    ]
    if max_file_bytes is not None:
        cmd.extend(["-MaxFileBytes", str(max_file_bytes)])

    return subprocess.run(cmd, env=env, capture_output=True, text=True)


def test_windows_surefire_sanitizer_preserves_test_names_and_redacts_json_and_attr_secrets(
    tmp_path: Path,
) -> None:
    in_dir = tmp_path / "in"
    out_dir = tmp_path / "out"
    in_dir.mkdir(parents=True)

    runner_temp_fake = str(tmp_path / "fake_runner_temp")
    xml_payload = f"""<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="com.somnisense.advanced.SampleTokenTest" tests="3" failures="1" errors="0" skipped="0" time="0.50">
  <properties>
    <property name="spring.datasource.password" value="SuperSecretDbPwd123!"/>
    <property name="json.blob" value='{{"password":"PropJsonPwd99","access_token":"PropJsonTok99"}}'/>
    <property name="user.home" value="{runner_temp_fake}"/>
  </properties>
  <testcase name="refreshTokenBeforeUpload" classname="com.somnisense.advanced.BffAuthTest" time="0.10"/>
  <testcase name="bearerAuthAndTokenValidation" classname="com.somnisense.advanced.BffAuthTest" time="0.20">
    <failure message='Status expected:&lt;202&gt; but was:&lt;409&gt; calling jdbc:postgresql://db_user:topsecret@127.0.0.1:5434/somnisense_advanced with Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig and {{"password":"JsonAttrPwd!1","accessToken":"json.access.tok_77"}} under {runner_temp_fake}\\work' type="java.lang.AssertionError">
stack trace with secret=VerySecretValue42 and Authorization: Bearer super.jwt.token_value and {{"password":"BodyJsonPassword!","access_token":"body_json_access_tok","refresh_token":"body_json_refresh_tok"}}
    </failure>
  </testcase>
  <testcase name="normalSuccessCase" classname="com.somnisense.advanced.BffAuthTest" time="0.20"/>
  <system-out>SENSITIVE_STDOUT password=LeakyStdoutPwd {{"password":"StdoutJsonPwd"}} {runner_temp_fake}</system-out>
  <system-err>SENSITIVE_STDERR token=LeakyStderrTok {{"access_token":"StderrJsonTok"}}</system-err>
</testsuite>
"""
    (in_dir / "TEST-Sample-phase2-windows.xml").write_text(xml_payload, encoding="utf-8")

    proc = _run_sanitizer(in_dir, out_dir, runner_temp_fake)
    assert proc.returncode == 0, proc.stderr

    summary = json.loads(proc.stdout.strip().splitlines()[-1])
    assert summary["reports"] == 1
    assert summary["tests"] == 3
    assert summary["failures"] == 1
    assert summary["errors"] == 0
    assert summary["skipped"] == 0
    assert summary["problems"] == 1

    sanitized_text = (out_dir / "TEST-Sample-phase2-windows.xml").read_text(encoding="utf-8")

    # XML stays cleanly parseable and preserves testsuite/testcase names and counts
    tree = ET.fromstring(sanitized_text)
    assert tree.attrib["name"] == "com.somnisense.advanced.SampleTokenTest"
    assert tree.attrib["tests"] == "3"
    assert tree.attrib["failures"] == "1"
    test_names = [tc.attrib["name"] for tc in tree.findall("testcase")]
    assert test_names == [
        "refreshTokenBeforeUpload",
        "bearerAuthAndTokenValidation",
        "normalSuccessCase",
    ]

    # Properties, system-out, system-err are stripped
    assert tree.find("properties") is None
    assert tree.find("system-out") is None
    assert tree.find("system-err") is None

    # Legitimate failure assertion diagnostics remain intact
    failure_el = tree.find("./testcase/failure")
    assert failure_el is not None
    assert "Status expected:<202> but was:<409>" in failure_el.attrib["message"]
    assert "<runner-temp>" in failure_el.attrib["message"]

    # Every raw secret/credential (including JSON-quoted fields) is scrubbed
    for leaked in (
        "SuperSecretDbPwd123",
        "PropJsonPwd99",
        "PropJsonTok99",
        "topsecret@127.0.0.1",
        "eyJhbGciOiJIUzI1NiJ9.payload.sig",
        "JsonAttrPwd!1",
        "json.access.tok_77",
        "VerySecretValue42",
        "super.jwt.token_value",
        "BodyJsonPassword!",
        "body_json_access_tok",
        "body_json_refresh_tok",
        "LeakyStdoutPwd",
        "StdoutJsonPwd",
        "LeakyStderrTok",
        "StderrJsonTok",
        runner_temp_fake,
    ):
        assert leaked not in sanitized_text

    assert "jdbc:[REDACTED]" in sanitized_text
    assert "Bearer [REDACTED]" in sanitized_text
    assert '"password":"[REDACTED]"' in failure_el.attrib["message"]
    assert '"accessToken":"[REDACTED]"' in failure_el.attrib["message"]
    assert '"password":"[REDACTED]"' in (failure_el.text or "")
    assert '"access_token":"[REDACTED]"' in (failure_el.text or "")
    assert '"refresh_token":"[REDACTED]"' in (failure_el.text or "")


def test_windows_surefire_sanitizer_prohibits_dtd_and_rejects_malformed_or_oversized_xml(
    tmp_path: Path,
) -> None:
    # 1. DTD / entity declarations must be rejected (XXE defense)
    dtd_in = tmp_path / "dtd_in"
    dtd_in.mkdir()
    (dtd_in / "TEST-Dtd-phase2-windows.xml").write_text(
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<!DOCTYPE testsuite [ <!ENTITY xxe "evil"> ]>\n'
        '<testsuite name="X" tests="1" failures="0" errors="0" skipped="0" time="0.1">'
        '<testcase name="a" classname="X" time="0.1"/></testsuite>\n',
        encoding="utf-8",
    )
    dtd_proc = _run_sanitizer(dtd_in, tmp_path / "dtd_out", str(tmp_path))
    assert dtd_proc.returncode != 0

    # 2. Malformed XML must be rejected safely
    bad_in = tmp_path / "bad_in"
    bad_in.mkdir()
    (bad_in / "TEST-Bad-phase2-windows.xml").write_text(
        "<testsuite><unclosed>", encoding="utf-8"
    )
    bad_proc = _run_sanitizer(bad_in, tmp_path / "bad_out", str(tmp_path))
    assert bad_proc.returncode != 0

    # 3. Oversized file must be rejected safely
    big_in = tmp_path / "big_in"
    big_in.mkdir()
    (big_in / "TEST-Big-phase2-windows.xml").write_text(
        '<?xml version="1.0" encoding="UTF-8"?>'
        '<testsuite name="Big" tests="1" failures="0" errors="0" skipped="0" time="0.1">'
        f'<testcase name="t" classname="Big" time="0.1"><failure message="{"x" * 1024}"/></testcase>'
        "</testsuite>",
        encoding="utf-8",
    )
    big_proc = _run_sanitizer(big_in, tmp_path / "big_out", str(tmp_path), max_file_bytes=256)
    assert big_proc.returncode != 0
