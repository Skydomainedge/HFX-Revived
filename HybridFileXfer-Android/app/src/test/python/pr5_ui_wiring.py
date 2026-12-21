"""Host regression for actual PR5 page/dialog/adapter methods (no Android timing claim)."""
from pathlib import Path
import argparse
import ctypes
import json
import os
import re
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('output', help='New directory below this repo build/pr0/pr5')
parser.add_argument('--source-ref', help='Optional local Git revision for red reproduction')
args = parser.parse_args()
repo = next(p for p in Path(__file__).resolve().parents if (p / 'scripts/hfx_gate.py').exists())
out = Path(args.output).resolve()
assert out.is_relative_to(repo / 'build/pr0/pr5'), out
out.mkdir(parents=True, exist_ok=False)
src = out / 'src'
package = 'top/weixiansen574/hybridfilexfer/'
prod = 'HybridFileXfer-Android/app/src/main/java/' + package

def read(name):
    path = prod + name + '.java'
    if args.source_ref:
        return subprocess.check_output(['git', 'show', args.source_ref + ':' + path], cwd=repo).decode('utf-8')
    return (repo / path).read_text(encoding='utf-8')

def method(source, name):
    found = re.search(r'(?:public|private|protected)[^\n{};]* ' + name + r'[(]', source)
    if not found:
        return ''
    pos = source.index('{', found.end())
    depth, end = 1, pos + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[found.start():end]

def methods(name, names):
    source = read(name)
    return '\n'.join(method(source, n) for n in names)

def put(name, value):
    path = src / name
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(value, encoding='utf-8', newline='\n')

put(package + 'ActivityTaskOwner.java', read('ActivityTaskOwner'))
template = Path(__file__).with_suffix('.java.in').read_text(encoding='utf-8')
for key, name, names in [
    ('PAGE', 'TransferActivity', ['onOptionsItemSelected', 'setupPanels', 'onServiceConnected',
                                'onServiceDisconnected', 'onBindingDied', 'onNullBinding',
                                'onDestroy', 'disposePanels', 'ownPanelDialog']),
    ('FILES', 'listadapter/FileSelectAdapter', ['FileSelectAdapter', 'cd', 'jump', 'refresh', 'back', 'loading',
        'cancelLoading', 'changeFiles', 'listFilesASync', 'mkdirOwned', 'dispose',
        'getCurrentDir', 'getCurrentDirectory', 'createNewDirPositions', 'ownDialog', 'isDisposed']),
    ('REMOTE', 'listadapter/RemoteFileSelectAdapter', ['mkdir', 'handleListException',
        'onConnectionLost', 'handleRequestFailure']),
]:
    template = template.replace('__' + key + '__', methods(name, names))
bookmarks = read('listadapter/BookmarkAdapter')
bookmarks = bookmarks[bookmarks.index('public class BookmarkAdapter'):].replace('public class', 'static class', 1)
template = template.replace('__BOOKMARKS__', bookmarks)
resources = {}
for kind in ('id', 'string', 'layout'):
    resources[kind] = sorted(set(re.findall(r'R\.' + kind + r'\.(\w+)', template)))
template = template.replace('__RESOURCES__', '\n'.join(
    'static class ' + kind + ' { ' + ' '.join('static final int ' + name + '=' + str(i + 1) + ';'
        for i, name in enumerate(names)) + ' }' for kind, names in resources.items()))
put(package + 'Pr5UiHarness.java', template)
put('android/util/Log.java', 'package android.util; public class Log { public static int w(String t,String m){return 0;} }')
temp = out / 't'
temp.mkdir()
env = os.environ.copy()
java_temp = str(temp)
if os.name == 'nt':
    buffer = ctypes.create_unicode_buffer(32768)
    assert ctypes.windll.kernel32.GetShortPathNameW(java_temp, buffer, len(buffer))
    assert os.path.samefile(temp, buffer.value)
    java_temp = buffer.value
env['JAVA_TOOL_OPTIONS'] = '-XX:-UsePerfData -Duser.language=en -Duser.country=US -Djava.io.tmpdir=' + java_temp
for key in ('TEMP', 'TMP', 'TMPDIR'):
    env[key] = str(temp)
classes = out / 'classes'
classes.mkdir()
commands = [['javac', '-encoding', 'UTF-8', '-d', str(classes), *map(str, src.rglob('*.java'))],
            ['java', '-cp', str(classes), 'top.weixiansen574.hybridfilexfer.Pr5UiHarness']]
results = []
with (out / 'wiring.log').open('w', encoding='utf-8', newline='\n') as log:
    for command in commands:
        result = subprocess.run(command, cwd=repo, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors='replace')
        log.write(result.stdout)
        results.append(dict(command=command, exit=result.returncode))
        if result.returncode:
            break
code = results[-1]['exit']
(out / 'summary.json').write_text(json.dumps(dict(exit=code, source_ref=args.source_ref, commands=results,
    limitation='Actual production methods with deterministic Android/Binder/UI stubs; no device timing assertion.'), indent=2) + '\n', encoding='utf-8')
print(json.dumps(dict(exit=code, log=str(out / 'wiring.log'), output=result.stdout[-3000:])))
raise SystemExit(code)
