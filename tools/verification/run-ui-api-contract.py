#!/usr/bin/env python3
"""Compile an external NativeKit UI consumer against the current compiler and public API.

Run only under the canonical nativekit-kmp/scripts/build.py service, for example:

  nativekit-task python3 /home/desktop/.codex/skills/nativekit-kmp/scripts/build.py \
    --repo /path/to/nativekit --label ui-api-contract -- \
    python3 tools/verification/run-ui-api-contract.py \
    --init-script /tmp/nativekit-integration.init.gradle \
    --targets linuxX64,wasmJs --cases positive,privacy,context

For all-nine-Native positive KLIB coverage, use --targets with the nine native target
names and --cases positive. This driver invokes the SDK's absolute ./gradlew sequentially,
offline, with one worker. It accepts an explicit absolute --gradle override and does not
acquire its own build lock.
"""

import argparse
import datetime
import hashlib
import json
import os
import pathlib
import re
import subprocess
import sys


CASES = ("positive", "privacy", "context")
TARGETS = (
    "linuxX64", "linuxArm64", "androidNativeArm64", "androidNativeX64",
    "iosArm64", "iosSimulatorArm64", "macosArm64", "macosX64", "mingwX64", "wasmJs",
)
MAX_LOG_BYTES = 8 * 1024 * 1024
IR_CONTEXT_DIAGNOSTIC = "A NativeKit @Composable call is only allowed in a @Composable context"
PRIVACY_WITNESSES = {
    "removed_legacy_UiModifier_import": re.compile(r"unresolved reference[^\n]*UiModifier|UiModifier[^\n]*unresolved reference", re.I),
    "internal_raw_Modifier_constructor": re.compile(r"(?:<init>|constructor)[^\n]*(?:internal|invisible)|(?:internal|invisible)[^\n]*(?:<init>|constructor)", re.I),
    "internal_raw_Modifier_width_getter": re.compile(r"width[^\n]*(?:internal|invisible)|(?:internal|invisible)[^\n]*width", re.I),
    "internal_UiScope": re.compile(r"UiScope[^\n]*internal|internal[^\n]*UiScope", re.I),
    "internal_UiState": re.compile(r"UiState[^\n]*internal|internal[^\n]*UiState", re.I),
    "internal_scope_access": re.compile(r"currentScope[^\n]*internal|internal[^\n]*currentScope", re.I),
    "InternalUiApi_opt_in": re.compile(r"InternalUiApi|requires opt-in|needs opt-in|NativeKit UI engine", re.I),
}
INFRASTRUCTURE_ERRORS = (
    "could not resolve all files",
    "could not resolve all artifacts",
    "could not find",
    "could not download",
    "could not get resource",
    "no matching variant",
    "plugin [id:",
    "task 'compilekotlin",
    "gradle build daemon disappeared",
    "unable to start the daemon",
    "could not create service of type",
    "kotlin/native compiler download",
)


def now_utc():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(65536), b""):
            digest.update(block)
    return digest.hexdigest()


def parse_names(value, allowed, label):
    names = [name.strip() for name in value.split(",") if name.strip()]
    if not names or len(names) != len(set(names)) or any(name not in allowed for name in names):
        raise ValueError(f"{label} must be a comma-separated subset of {', '.join(allowed)}")
    return names


def verify_canonical_service():
    if os.geteuid() != 1000:
        raise RuntimeError("Run through the canonical NativeKit build.py service as SDK user 1000")
    try:
        cgroup = pathlib.Path("/proc/self/cgroup").read_text()
    except OSError as error:
        raise RuntimeError("Cannot confirm canonical NativeKit build service") from error
    if "/nativekit-development.slice/" not in cgroup or not re.search(r"/nativekit-build-[^/\n]+\.service(?:\n|$)", cgroup):
        raise RuntimeError("Run under the canonical nativekit-kmp build.py aggregate service")


def expected_outcome(case, return_code, output, task_name):
    if any(marker in output.lower() for marker in INFRASTRUCTURE_ERRORS):
        return False, "infrastructure-error", []

    task_match = re.search(
        rf"^> Task :ui-api-contract:{re.escape(task_name)}(?:\s+(.*))?$",
        output,
        re.MULTILINE,
    )
    if task_match is None:
        return False, "compile-task-not-observed", []
    task_status = (task_match.group(1) or "").upper()
    if "NO-SOURCE" in task_status or "SKIPPED" in task_status:
        return False, "compile-task-not-executed", []

    if case == "positive":
        ok = return_code == 0 and "BUILD SUCCESSFUL" in output
        return ok, "positive-compile-success" if ok else "positive-compile-failed", []

    if return_code == 0 or "BUILD FAILED" not in output:
        return False, "negative-case-unexpected-success", []
    if case == "context":
        count = output.count(IR_CONTEXT_DIAGNOSTIC)
        ok = count == 2
        return ok, "IR-context-diagnostics" if ok else "IR-context-witness-missing", [
            {"id": "invalid_composable_context_calls", "matches": count, "expected": 2}
        ]

    witnesses = []
    for witness_id, pattern in PRIVACY_WITNESSES.items():
        count = len(pattern.findall(output))
        minimum = 1
        witnesses.append({"id": witness_id, "matches": count, "minimum": minimum})
    ok = all(witness["matches"] >= witness["minimum"] for witness in witnesses)
    return ok, "privacy-boundary-diagnostics" if ok else "privacy-witness-missing", witnesses


def source_inventory(project_dir, case):
    case_dir = project_dir / case / "src" / "commonMain" / "kotlin"
    files = sorted(path for path in case_dir.rglob("*.kt") if path.is_file())
    if not files:
        raise RuntimeError(f"No Kotlin source found for selected case: {case}")
    return {path.relative_to(project_dir).as_posix(): sha256(path) for path in files}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=pathlib.Path, default=pathlib.Path(__file__).resolve().parents[2])
    parser.add_argument("--targets", default="linuxX64,wasmJs")
    parser.add_argument("--cases", default="positive,privacy,context")
    parser.add_argument("--gradle", type=pathlib.Path, help="optional absolute Gradle executable override; defaults to <repo>/gradlew")
    parser.add_argument("--init-script", type=pathlib.Path, required=True, help="absolute existing pinned Gradle init script")
    parser.add_argument("--timeout-seconds", type=int, default=3600)
    args = parser.parse_args()

    try:
        verify_canonical_service()
        targets = parse_names(args.targets, TARGETS, "targets")
        cases = parse_names(args.cases, CASES, "cases")
        if args.timeout_seconds < 60:
            raise ValueError("timeout-seconds must be at least 60")
        repo = args.repo.resolve()
        project_dir = repo / "verification" / "ui-api-contract"
        build_script = project_dir / "build.gradle.kts"
        if not (repo / "settings.gradle.kts").is_file() or not build_script.is_file():
            raise RuntimeError("SDK root or ui-api-contract project mapping is missing")
        gradle_path = args.gradle if args.gradle is not None else repo / "gradlew"
        if not gradle_path.is_absolute():
            raise ValueError("Gradle executable path must be absolute")
        gradle_path = gradle_path.resolve(strict=True)
        if not gradle_path.is_file() or not os.access(gradle_path, os.X_OK):
            raise RuntimeError(f"Gradle executable is not an executable file: {gradle_path}")
        init_script = args.init_script
        if not init_script.is_absolute():
            raise ValueError("Init script path must be absolute")
        init_script = init_script.resolve(strict=True)
        if not init_script.is_file():
            raise RuntimeError(f"Pinned Gradle init script does not exist: {init_script}")

        run_id = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ") + f"-{os.getpid()}"
        report_dir = repo / "build" / "verification" / "ui-api-contract" / run_id
        report_dir.mkdir(parents=True, exist_ok=False)
        report_path = report_dir / "result.json"
        report = {
            "schema": 1,
            "run_id": run_id,
            "started_at_utc": now_utc(),
            "repo": str(repo),
            "targets": targets,
            "cases": cases,
            "gradle_command": str(gradle_path),
            "gradle_flags": ["-I", str(init_script), "--offline", "--no-daemon", "--no-configuration-cache", "--no-build-cache", "--max-workers=1", "-Dorg.gradle.jvmargs=-Xmx1100m -XX:MaxMetaspaceSize=384m -Dfile.encoding=UTF-8", "-Pkotlin.native.jvmArgs=-Xmx768m", "-Pkotlin.compiler.execution.strategy=in-process", "--console=plain"],
            "init_script": str(init_script),
            "init_script_sha256": sha256(init_script),
            "fixture_build_gradle_sha256": sha256(build_script),
            "results": [],
            "pending_cases": [
                {
                    "case": case,
                    "target": target,
                    "task": f":ui-api-contract:compileKotlin{target[0].upper() + target[1:]}",
                }
                for case in cases
                for target in targets
            ],
            "stop_reason": None,
            "status": "running",
        }
        report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

        stopped_early = False
        for case in cases:
            inventory = source_inventory(project_dir, case)
            for target in targets:
                task_name = "compileKotlin" + target[0].upper() + target[1:]
                log_path = report_dir / f"{case}-{target}.log"
                command = [
                    str(gradle_path),
                    "-I",
                    str(init_script),
                    "--offline",
                    "--no-daemon",
                    "--no-configuration-cache",
                    "--no-build-cache",
                    "--max-workers=1",
                    "-Dorg.gradle.jvmargs=-Xmx1100m -XX:MaxMetaspaceSize=384m -Dfile.encoding=UTF-8",
                    "-Pkotlin.native.jvmArgs=-Xmx768m",
                    "-Pkotlin.compiler.execution.strategy=in-process",
                    "--console=plain",
                    f"-PdevTarget={target}",
                    f"-PuiContractCase={case}",
                    f":ui-api-contract:{task_name}",
                ]
                started = now_utc()
                timed_out = False
                with log_path.open("xb") as stream:
                    process = subprocess.Popen(command, cwd=repo, stdout=stream, stderr=subprocess.STDOUT)
                    try:
                        return_code = process.wait(timeout=args.timeout_seconds)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait()
                        return_code = 124
                        timed_out = True
                if log_path.stat().st_size > MAX_LOG_BYTES:
                    raise RuntimeError(f"Bounded case log exceeded {MAX_LOG_BYTES} bytes: {log_path}")
                output = log_path.read_text(encoding="utf-8", errors="replace")
                if timed_out:
                    ok, outcome, witnesses = False, "task-timeout", []
                else:
                    ok, outcome, witnesses = expected_outcome(case, return_code, output, task_name)
                report["results"].append({
                    "case": case,
                    "target": target,
                    "task": f":ui-api-contract:{task_name}",
                    "command": command,
                    "started_at_utc": started,
                    "finished_at_utc": now_utc(),
                    "return_code": return_code,
                    "timed_out": timed_out,
                    "outcome": outcome,
                    "expected_contract_observed": ok,
                    "witnesses": witnesses,
                    "source_sha256": inventory,
                    "log": str(log_path.relative_to(repo)),
                })
                report["pending_cases"].pop(0)
                fatal = (
                    timed_out
                    or outcome in ("infrastructure-error", "compile-task-not-observed")
                    or (case == "positive" and not ok)
                )
                if fatal:
                    reason = "task-timeout" if timed_out else outcome
                    report["stop_reason"] = {
                        "case": case,
                        "target": target,
                        "task": f":ui-api-contract:{task_name}",
                        "reason": reason,
                    }
                    report["status"] = "failed"
                    report["finished_at_utc"] = now_utc()
                    report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
                    print(f"{case}/{target}: stopped after {reason}; log={log_path}", flush=True)
                    stopped_early = True
                    break
                report["status"] = "running"
                report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
                print(f"{case}/{target}: {outcome}; log={log_path}", flush=True)
            if stopped_early:
                break

        passed = all(result["expected_contract_observed"] for result in report["results"])
        if not stopped_early:
            report["status"] = "passed" if passed else "failed"
            report["finished_at_utc"] = now_utc()
            report_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"ui-api-contract {report['status']}: {report_path}", flush=True)
        return 0 if passed else 1
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        print(f"ui-api-contract infrastructure error: {error}", file=sys.stderr, flush=True)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
