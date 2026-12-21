#!/usr/bin/env python3
"""Measure the real engine process from before shutdown write to observed exit."""
from __future__ import annotations
import argparse
import json
import os
from pathlib import Path
import queue
import subprocess
import sys
import threading
import time


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--java', default='java')
    parser.add_argument('--serial', help='Explicitly authorized USB device; requires a running HFX listener')
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--exercise-cancel', action='store_true', help='Authorized synthetic USB transfer regression')
    args = parser.parse_args()
    if not args.jar.is_file():
        parser.error('--jar must name an existing production engine JAR')
    if args.exercise_cancel and not args.serial:
        parser.error('--exercise-cancel requires an explicitly authorized --serial')
    repo = Path(__file__).resolve().parents[1]
    out = args.out.resolve()
    if not out.is_relative_to((repo / 'build/pr0').resolve()) or out.exists():
        parser.error('--out must be a new directory below this repository build/pr0')
    out.mkdir(parents=True)
    temporary = out / 'tmp'
    temporary.mkdir()
    env = os.environ.copy()
    for name in ('TEMP', 'TMP', 'TMPDIR'):
        env[name] = str(temporary)
    env.pop('JAVA_TOOL_OPTIONS', None)
    process = subprocess.Popen([
        args.java, '-XX:-UsePerfData', '-Duser.home=' + str(out / 'home'),
        '-Djava.io.tmpdir=' + str(temporary), '-jar', str(args.jar.resolve()),
        '--ipc=stdio', '--no-mdns',
    ], cwd=out, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
        stderr=subprocess.PIPE, text=True, encoding='utf-8', errors='replace')
    responses: queue.Queue[dict] = queue.Queue()
    events: list[dict] = []

    def read_stdout() -> None:
        for line in process.stdout:
            try:
                obj = json.loads(line)
                if 'id' in obj:
                    responses.put(obj)
                elif obj.get('method') in ('transfer.progress', 'transfer.completed', 'transfer.error'):
                    events.append(obj)
            except ValueError:
                pass

    def drain_stderr() -> None:
        for _ in process.stderr:
            pass  # Identity-bearing production logs are never retained.

    threading.Thread(target=read_stdout, daemon=True).start()
    threading.Thread(target=drain_stderr, daemon=True).start()

    def send(number: int, method: str, params: dict | None = None) -> None:
        process.stdin.write(json.dumps({'jsonrpc': '2.0', 'id': number, 'method': method, 'params': params or {}}) + '\n')
        process.stdin.flush()

    result: dict = {'clock': 'time.monotonic_ns', 'limit_ms': 3500, 'case': 'idle_production_process'}
    remote='/sdcard/HFX_PR4_CANCEL_20261221/session'

    def adb(*command: str) -> subprocess.CompletedProcess:
        return subprocess.run([args.adb, '-s', args.serial, *command], capture_output=True, timeout=30)

    def exercise() -> dict:
        senddir=out/'send';senddir.mkdir()
        content=bytes(range(256))*32768
        normal=senddir/'hfx-cancel-normal.bin';normal.write_bytes(content)
        large=senddir/'hfx-cancel-large.bin'
        with large.open('wb') as stream:
            for _ in range(32):stream.write(content)
        assert adb('shell','mkdir','-p',remote).returncode==0
        number=10
        def rpc(method: str, params: dict | None = None) -> dict:
            nonlocal number
            number+=1;send(number,method,params)
            obj=responses.get(timeout=20)
            assert obj.get('id')==number and 'result' in obj, 'transfer RPC failed'
            return obj['result']
        def settled(begin: int, expected: str) -> None:
            deadline=time.monotonic()+15
            while time.monotonic()<deadline:
                if any(e.get('method')==expected for e in events[begin:]) and rpc('engine.get_snapshot').get('state')=='CONNECTED':return
                time.sleep(.025)
            raise AssertionError('transfer did not settle')
        try:
            begin=len(events)
            assert rpc('transfer.start',{'direction':'upload','srcDir':str(senddir),'dstDir':remote,'files':[str(normal)]}).get('ok')
            settled(begin,'transfer.completed')
            received=adb('exec-out','cat',remote+'/'+normal.name)
            assert received.returncode==0 and received.stdout==content, 'normal upload bytes differ'
            begin=len(events)
            assert rpc('transfer.start',{'direction':'upload','srcDir':str(senddir),'dstDir':remote,'files':[str(large)]}).get('ok')
            deadline=time.monotonic()+10
            while not any(e.get('method')=='transfer.progress' and e.get('params',{}).get('transferredBytes',0)>0 for e in events[begin:]):
                assert time.monotonic()<deadline,'in-flight progress unavailable'
                time.sleep(.01)
            assert rpc('engine.get_snapshot').get('state')=='TRANSFERRING'
            assert rpc('transfer.cancel').get('ok'), 'cancel not signalled'
            settled(begin,'transfer.error')
            assert not any(e.get('method')=='transfer.completed' for e in events[begin:]), 'cancel reported success'
            exists=adb('shell','test','-e',remote+'/'+large.name)
            assert exists.returncode==1, 'cancelled destination remains'
            stage=adb('shell','find',remote,'-maxdepth','1','-name','.hfx-receive-*','-print')
            assert stage.returncode==0 and not stage.stdout.strip(), 'cancelled staging remains'
            destination=out/'receive'/'reuse';destination.mkdir()
            begin=len(events)
            assert rpc('transfer.start',{'direction':'download','srcDir':remote,'dstDir':str(destination),'files':[remote+'/'+normal.name]}).get('ok')
            settled(begin,'transfer.completed')
            assert (destination/normal.name).read_bytes()==content, 'post-cancel reuse bytes differ'
            return {'normal_upload_bytes':len(content),'cancel_in_flight':True,'cancel_reported_error':True,
                    'cancelled_target_absent':True,'cancelled_stage_absent':True,'post_cancel_reuse_bytes':len(content)}
        finally:
            # Only known synthetic names in the dedicated test directory; never recursive receiver deletion.
            adb('shell','rm','-f',remote+'/'+normal.name,remote+'/'+large.name)
            adb('shell','rmdir',remote)
            large.unlink(missing_ok=True)
    try:
        send(1, 'engine.get_snapshot')
        ready = responses.get(timeout=15)
        assert ready.get('id') == 1 and 'result' in ready, 'engine not ready'
        result['initial_state'] = ready['result'].get('state')
        shutdown_id = 2
        if args.serial:
            receive = out / 'receive'
            receive.mkdir()
            send(2, 'session.connect', {'mode': 'adb', 'serial': args.serial, 'homeDir': str(receive),
                                       'adbPath': args.adb, 'adbLegacy': True, 'adbStreams': 1})
            connect = responses.get(timeout=20)
            assert connect.get('result', {}).get('ok') is True, 'session not connected'
            send(3, 'engine.get_snapshot')
            snapshot = responses.get(timeout=5)
            assert snapshot.get('result', {}).get('state') == 'CONNECTED', 'session not connected'
            result.update(case='connected_usb_production_process', state_before_shutdown='CONNECTED')
            if args.exercise_cancel:
                result['transfer_regression']=exercise()
            time.sleep(0.25)  # Preparation only; lets the independent Android observer see CONNECTED.
            shutdown_id = 4
        start = time.monotonic_ns()  # Before serialization, write and flush; never reset.
        send(shutdown_id, 'engine.shutdown')
        response = responses.get(timeout=3.5)
        response_at = time.monotonic_ns()
        remaining = max(0.001, (3_500_000_000 - (response_at - start)) / 1_000_000_000)
        code = process.wait(timeout=remaining)
        exited_at = time.monotonic_ns()  # Conservative bound on the actual process exit.
        elapsed = exited_at - start
        result.update(shutdown_response_ok=response.get('id') == shutdown_id and response.get('result', {}).get('ok') is True,
                      response_ns=response_at - start, exit_observed_ns=elapsed,
                      process_exit=code, end_to_end_ms=round(elapsed / 1_000_000, 3),
                      includes_all_intervals=True, forced_termination=False)
        passed = code == 0 and result['shutdown_response_ok'] and elapsed <= 3_500_000_000
    except (subprocess.TimeoutExpired, queue.Empty, AssertionError, BrokenPipeError) as failure:
        passed = False
        result.update(failure=type(failure).__name__, forced_termination=False)
        if 'start' in locals():
            result['timeout_observed_ns'] = time.monotonic_ns() - start
    finally:
        if process.poll() is None:
            # EOF is an independent normal cleanup attempt, never credited to the measured gate.
            process.stdin.close()
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                result['process_still_alive'] = True
        else:
            process.stdin.close()
    result['gate_exit'] = 0 if passed else 1
    text = json.dumps(result, indent=2) + '\n'
    (out / 'result.json').write_text(text, encoding='utf-8', newline='\n')
    print(text, end='')
    return result['gate_exit']


if __name__ == '__main__':
    sys.exit(main())
