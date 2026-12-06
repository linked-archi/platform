#!/usr/bin/env python3
"""Pin and test an isolated RDF4J validation/derivation subset against read-only semantic assets."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
MODULE = ROOT / 'qualification/rules'
LOCK = ROOT / 'config/rule-qualification.lock.json'
BUILD_FILES = ['build.gradle.kts', 'settings.gradle.kts', 'gradle.properties', 'gradlew',
               'gradle/wrapper/gradle-wrapper.properties', 'gradle/wrapper/gradle-wrapper.jar',
               'app/build.gradle.kts', 'integration/build.gradle.kts', 'qualification/rules/build.gradle.kts']
FILES = ['core/core-onto.ttl']
for version, stem in [('3.2', 'archimate3.2'), ('4.0', 'archimate4')]:
    FILES.extend(f'modelingLanguages/archimate/{version}/{stem}-{suffix}.ttl'
                 for suffix in ['onto', 'derivation-rules', 'element-shapes', 'relationship-shapes', 'relationship-tables'])
FILES.extend(f'frameworks/TIME/time-{suffix}.ttl' for suffix in ['onto', 'shapes', 'derivation'])


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def source_hash():
    paths = [MODULE / 'build.gradle.kts', MODULE / 'cases.json', ROOT / 'scripts/qualify-rules.py',
             *(ROOT / name for name in BUILD_FILES), *sorted((MODULE / 'src').rglob('*'))]
    payload = {str(path.relative_to(ROOT)): sha(path) for path in paths if path.is_file()}
    return hashlib.sha256(json.dumps(payload, sort_keys=True).encode()).hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--update-lock', action='store_true')
    parser.add_argument('--write-summary', action='store_true')
    args = parser.parse_args()
    assets = Path(os.environ.get('SEMANTIC_ASSETS', ROOT.parents[2] / 'linked-archi-meta')).resolve()
    hashes = {name: sha(assets / name) for name in FILES}
    runtime = dict(line.split('=', 1) for line in (ROOT / 'config/runtime.env').read_text().splitlines()
                   if line and not line.startswith('#'))
    image = runtime['BUILD_JDK_IMAGE']
    properties = dict(line.split('=', 1) for line in (ROOT / 'gradle.properties').read_text().splitlines()
                      if line and not line.startswith('#'))
    rdf4j = properties.get('rdf4jVersion')
    build_hashes = {name: sha(ROOT / name) for name in BUILD_FILES}
    if not rdf4j:
        raise ValueError('The qualification module must pin its RDF4J version')
    assert '@sha256:' in image, 'A digest-pinned JDK image is required'
    if args.update_lock:
        revision = subprocess.run(['git', '-C', str(assets), 'rev-parse', 'HEAD'], capture_output=True, text=True, check=True).stdout.strip()
        modified = subprocess.run(['git', '-C', str(assets), 'status', '--porcelain', '--', *FILES], capture_output=True, text=True, check=True).stdout
        LOCK.write_text(json.dumps({'schemaVersion': 'linked-archi.rule-qualification-lock/v1', 'rdf4jVersion': rdf4j,
            'buildJdkImage': image, 'buildFiles': build_hashes, 'semanticAssets': hashes,
            'sourceObservation': {'revision': revision, 'selectedPathsModified': bool(modified)}}, indent=2) + '\n')
        print('Recorded selected rule/shape asset hashes; no sibling files changed.')
        return
    lock = json.loads(LOCK.read_text())
    if lock['semanticAssets'] != hashes or lock.get('buildJdkImage') != image or lock.get('buildFiles') != build_hashes or lock['rdf4jVersion'] != rdf4j:
        raise ValueError('Rule qualification dependencies changed; review and explicitly refresh the separate qualification lock.')
    before = source_hash()
    lock_sha = sha(LOCK)
    output = ROOT / '.local/rule-qualification'
    output.mkdir(parents=True, exist_ok=True)
    run = Path(tempfile.mkdtemp(prefix='run.', dir=output))
    staged = run / 'assets'
    for name in FILES:
        destination = staged / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(assets / name, destination)
        assert sha(destination) == hashes[name], 'Asset changed while staging'
    reports = MODULE / 'build/test-results/test'
    if reports.exists(): shutil.rmtree(reports)
    observations = MODULE / 'build/qualification-observations.properties'
    observations.unlink(missing_ok=True)
    name = 'la-rules-proof-' + run.name.split('.', 1)[1].replace('_', '-')
    print(f'Rule qualification evidence: {run}', flush=True)
    command = ['docker', 'run', '--rm', '--name', name, '--memory', '2048m',
               '-v', f'{ROOT}:/build', '-v', f'{staged}:/assets:ro', '-w', '/build',
               '-e', 'RULE_ASSETS=/assets', '-e', 'GRADLE_USER_HOME=/build/.local/gradle-cache', image,
               './gradlew', '--no-daemon', '--console=plain', '--rerun-tasks', ':qualification:rules:test']
    try:
        with (run / 'tests.log').open('w') as log:
            result = subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, timeout=600)
    finally:
        subprocess.run(['docker', 'rm', '--force', name], capture_output=True, timeout=30)
    cases = []
    for file in sorted(reports.glob('TEST-*.xml')):
        shutil.copyfile(file, run / file.name)
        for case in ET.parse(file).getroot().findall('testcase'):
            cases.append({'name': case.attrib['name'], 'class': case.attrib['classname'],
                          'passed': not any(case.find(tag) is not None for tag in ['failure', 'error', 'skipped'])})
    expected = json.loads((MODULE / 'cases.json').read_text())['cases']
    identities = lambda rows: {(case['class'], case['name']) for case in rows}
    passed = (result.returncode == 0 and len(cases) == len(expected)
              and identities(cases) == identities(expected) and all(case['passed'] for case in cases))
    assert source_hash() == before and sha(LOCK) == lock_sha, 'Qualification source or lock changed during execution'
    assert hashes == {name: sha(assets / name) for name in FILES}, 'Semantic assets changed during execution'
    observed = {}
    if observations.is_file():
        shutil.copyfile(observations, run / observations.name)
        for line in observations.read_text().splitlines():
            if line and not line.startswith('#') and '=' in line:
                key, value = line.split('=', 1); observed[key] = value
    summary = {'schemaVersion': 'linked-archi.rule-qualification/v1', 'createdAt': datetime.now(timezone.utc).isoformat(),
               'passed': passed, 'syntheticOnly': True, 'platformIntegration': 'not-implemented',
               'engine': f'RDF4J {rdf4j} ShaclSail + bounded SPARQL CONSTRUCT subset',
               'dependencyLockSha256': lock_sha, 'qualificationSourceSha256': before,
               'observations': observed, 'cases': cases,
               'gates': ['TIME legacy RDF-star syntax is not qualified; its dependent rules also lack explicit order.',
                         'ArchiMate rule coverage is representative, not exhaustive DR/PDR specification conformance.',
                         'Conditions, custom targets/functions, SERVICE, caller-selected graphs and new blank nodes are gated.',
                         'Hosted worker isolation, tenant authorization, durable provenance/publication and UI are not implemented.']}
    (run / 'summary.json').write_text(json.dumps(summary, indent=2) + '\n')
    if not passed:
        raise SystemExit(f'Qualification failed; inspect {run / "tests.log"}')
    if args.write_summary:
        (ROOT / 'contracts/qualification/rules.json').write_text(json.dumps(summary, indent=2) + '\n')
    print(f'PASS: {len(cases)} rule/validation checks; evidence: {run}')


if __name__ == '__main__':
    main()
