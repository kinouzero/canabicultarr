"""Plan a CI-gated release without exposing registry credentials."""
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from urllib.error import HTTPError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
VERSION = re.compile(r'(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-(alpha|beta|rc)\.(0|[1-9]\d*))?', re.ASCII)


DEFAULT_GHCR = 'ghcr.io/kinouzero/canabicultarr'
COMPOSE_APP_IMAGE = re.compile(r'^    image: \$\{APP_IMAGE:-[^}\r\n]+\}$', re.MULTILINE)


def compose_with_image(contents, version, ghcr=DEFAULT_GHCR):
    if not VERSION.fullmatch(version):
        raise ValueError('Invalid application version.')
    if len(COMPOSE_APP_IMAGE.findall(contents)) != 1:
        raise ValueError('Compose must define exactly one APP_IMAGE default.')
    return COMPOSE_APP_IMAGE.sub(f'    image: ${{APP_IMAGE:-{ghcr}:{version}}}', contents)


def android_baseline(release):
    """Select the signed update source without trusting URLs from release metadata."""
    if release is None:
        return {}
    assets = release.get('assets')
    if not isinstance(assets, list) or release.get('draft'):
        raise ValueError('Cannot identify the published Android release.')
    packages = [item for item in assets if item['name'].lower().endswith('.apk')]
    native = any(item['name'] == 'NATIVE-CHECKS.md' or item['name'].startswith('Canabicultarr-Native-')
                 for item in assets)
    if not packages and not native:
        return {}  # Desktop-only release before the first public APK.
    tag = release.get('tag_name', '')
    if len(packages) != 1 or not tag.startswith('v') or not VERSION.fullmatch(tag[1:]):
        raise ValueError('Expected exactly one Android package on a version tag.')
    apk = packages[0]
    name = f'Canabicultarr-Native-{tag[1:]}-android.apk'
    digest = apk.get('digest') or ''
    if (apk['name'] != name or apk.get('state') != 'uploaded'
            or not re.fullmatch(r'sha256:[a-f0-9]{64}', digest)):
        raise ValueError('Invalid published Android package or checksum.')
    return {'android_path': f'{tag}/{name}', 'android_sha256': digest[7:]}


def verify_tag_commit(repository, tag, sha, get):
    """Check the live tag again before each publication boundary."""
    reference = get(f'repos/{repository}/git/ref/tags/{tag}')
    if not reference:
        raise ValueError('An existing pushed version tag is required.')
    obj = reference.get('object', {})
    for _ in range(5):
        if obj.get('type') != 'tag':
            break
        annotated = get(f"repos/{repository}/git/tags/{obj['sha']}")
        obj = (annotated or {}).get('object', {})
    if obj.get('type') != 'commit' or obj.get('sha') != sha:
        raise ValueError('The version tag does not point to the tested commit.')


def release_notes(body=None):
    """Refresh only our section on an existing release, preserving editorial notes."""
    start = '<!-- canabicultarr-native:start -->'
    end = '<!-- canabicultarr-native:end -->'
    section = f"""{start}
## Native preview

Use a local profile or connect to a server. Back up your profile before updating.

- Android 8 or later · signed APK
- macOS 14 or later on Apple Silicon · ad hoc signed DMG without notarization
- Windows x64 · unsigned EXE
- Debian-based Linux AMD64 and ARM64 · DEB
- iPhone and iPad (iOS 17 or later) · [TestFlight by invitation](https://github.com/kinouzero/canabicultarr/wiki/native-clients#install-on-iphone-or-ipad-with-testflight) through a separate distribution step

In this build, **Tools → Light** requires an accessible ambient light sensor. Camera brightness no longer supplies readings.

See [installation and backups](https://github.com/kinouzero/canabicultarr/wiki/native-clients).
Check your download against `SHA256SUMS.txt`. See `NATIVE-CHECKS.md` for the checks run on this build.
{end}"""
    if body is not None and not isinstance(body, str):
        raise ValueError('Expected text for the release notes.')
    if not body:
        return section + '\n'
    if start not in body and end not in body:
        return section + '\n\n' + body
    if body.count(start) != 1 or body.count(end) != 1 or body.index(end) < body.index(start):
        raise ValueError('Review the native release notes markers before republishing.')
    return body[:body.index(start)] + section + body[body.index(end) + len(end):]


def release_plan(version, repository, username, sha, requested_tag, get, republish_sha=''):
    match = VERSION.fullmatch(version)
    if not match or not re.fullmatch(r'[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+', repository):
        raise ValueError('Invalid release version or repository.')
    if not re.fullmatch(r'[a-z0-9][a-z0-9_.-]{1,62}', username):
        raise ValueError('Configure a valid Docker Hub username.')
    if not re.fullmatch(r'[a-f0-9]{40}', sha):
        raise ValueError('A verified commit SHA is required.')
    tag = 'v' + version
    if requested_tag != tag:
        raise ValueError('Release tag must match frontend/package.json exactly.')
    release = get(f'repos/{repository}/releases/tags/{tag}')
    if release and release.get('draft'):
        raise ValueError('An existing draft requires review before publication.')
    published = release is not None
    republish = published and republish_sha == sha
    if republish and release.get('immutable'):
        raise ValueError('An immutable release cannot be republished.')
    if republish:
        # Catch damaged markers before making any changes to registries or assets.
        release_notes(release.get('body'))
    publish = not published or republish
    baseline = {}
    if publish:
        verify_tag_commit(repository, tag, sha, get)
        # On a republish, test what users can download before it is replaced.
        baseline = android_baseline(release) or android_baseline(get(f'repos/{repository}/releases/latest'))
    channel = match.group(4) or 'latest'
    ghcr = 'ghcr.io/' + repository.lower()
    hub = username + '/' + repository.split('/')[1].lower()
    return {**baseline, 'publish': str(publish).lower(), 'republish': str(republish).lower(), 'version': version, 'tag': tag,
            'prerelease': str(channel != 'latest').lower(), 'ghcr': ghcr, 'hub': hub,
            'image_tags': '\n'.join(f'{image}:{label}' for image in (ghcr, hub)
                                   for label in (version, channel, 'sha-' + sha[:12]))}


def verify_release_assets(release, manifest):
    """Match GitHub's uploaded assets against the locally verified checksums."""
    if not release or release.get('draft'):
        raise ValueError('The release is not published.')
    uploaded = {asset['name']: asset.get('digest') for asset in release['assets']
                if asset.get('state') == 'uploaded'}
    expected = {'SHA256SUMS.txt': hashlib.sha256(manifest).hexdigest()}
    for line in manifest.decode('utf-8').splitlines():
        digest, _, name = line.partition('  ')
        if not re.fullmatch('[a-f0-9]{64}', digest) or not name or name in expected:
            raise ValueError('Invalid local checksum manifest.')
        expected[name] = digest
    if len(expected) == 1:
        raise ValueError('Empty local checksum manifest.')
    for name, digest in expected.items():
        if uploaded.get(name) != 'sha256:' + digest:
            raise ValueError(f'Missing upload or unexpected GitHub checksum for {name}.')


def github_get(path):
    request = Request('https://api.github.com/' + path, headers={
        'Authorization': 'Bearer ' + os.environ['GH_TOKEN'],
        'Accept': 'application/vnd.github+json',
        'X-GitHub-Api-Version': '2022-11-28',
    })
    try:
        with urlopen(request, timeout=15) as response:
            result = json.loads(response.read(1024 * 1024))
            if not isinstance(result, dict):
                raise ValueError('Unexpected GitHub API response.')
            return result
    except HTTPError as error:
        if error.code == 404:
            return None
        raise RuntimeError(f'GitHub release check failed (HTTP {error.code}).') from None


def main(args):
    version = json.loads((ROOT / 'frontend/package.json').read_text())['version']
    if args in (['--check-tag'], ['--check-ref'], ['--notes']) or (len(args) == 2 and args[0] == '--check-assets'):
        tag = os.environ.get('RELEASE_TAG')
        if not VERSION.fullmatch(version) or tag != 'v' + version:
            sys.exit('Release tag must match frontend/package.json exactly.')
        if args[0] == '--check-tag':
            print(version)
            return
        repository = os.environ['GITHUB_REPOSITORY']
        if args[0] == '--check-ref':
            verify_tag_commit(repository, tag, os.environ['RELEASE_SHA'], github_get)
        elif args[0] == '--check-assets':
            release = github_get(f'repos/{repository}/releases/tags/{tag}')
            verify_release_assets(release, Path(args[1]).read_bytes())
            print('Published assets match the local checksums.')
        elif os.environ['REPUBLISH'] == 'true':
            release = github_get(f'repos/{repository}/releases/tags/{tag}')
            if not release or release.get('draft') or release.get('immutable'):
                sys.exit('Expected an existing, editable published release.')
            sys.stdout.write(release_notes(release['body']))
        else:
            if version == '0.3.0':
                print("""## What's new in 0.3.0

You can now keep a journal on your device or pair a native app with your existing server.
The new clients support local profiles, encrypted backups and manual Bluetooth readings on supported devices.
The server also adds device pairing, history corrections and pot changes without advancing the plant's stage.

**Before pairing**, back up your data and update your server or Desktop installation to 0.3.0.
The Native and Desktop installers are separate apps. [Choose your installation](https://github.com/kinouzero/canabicultarr/wiki/native-start).
""")
            print('## Container images for Linux AMD64 and ARM64\n')
            for key in ('GHCR_IMAGE', 'HUB_IMAGE'):
                print(f"`docker pull {os.environ[key]}:{version}`\n")
            print('## Desktop installers\n')
            print('- macOS Apple Silicon and Intel · ad hoc signed DMG without notarization')
            print('- Windows x64 · unsigned EXE')
            print('- Debian-based Linux AMD64 and ARM64 · DEB\n')
            sys.stdout.write(release_notes())
        return
    compose = ROOT / 'compose.yaml'
    contents = compose.read_text()
    if args == ['--sync-compose']:
        updated = compose_with_image(contents, version)
        if updated != contents:
            compose.write_text(updated)
        return
    if args:
        sys.exit('Usage: python3 scripts/release-metadata.py [--sync-compose | --check-tag | --check-ref | --notes | --check-assets SHA256SUMS.txt]')
    ghcr = 'ghcr.io/' + os.environ['GITHUB_REPOSITORY'].lower()
    if compose_with_image(contents, version, ghcr) != contents:
        sys.exit('Compose image does not match the release. Run python3 scripts/release-metadata.py --sync-compose before tagging.')
    plan = release_plan(version, os.environ['GITHUB_REPOSITORY'],
                        os.environ['DOCKERHUB_USERNAME'].strip().lower(),
                        os.environ['RELEASE_SHA'], os.environ['RELEASE_TAG'], github_get,
                        republish_sha=os.environ.get('REPUBLISH_RELEASE_SHA', ''))
    if plan['publish'] != 'true':
        sys.exit('The release already exists. Review it and set REPUBLISH_RELEASE_SHA to the tested commit before retrying.')
    with open(os.environ['GITHUB_OUTPUT'], 'a', encoding='utf-8') as output:
        for name, value in plan.items():
            if name == 'image_tags':
                output.write(f'{name}<<RELEASE_IMAGE_TAGS\n{value}\nRELEASE_IMAGE_TAGS\n')
            else:
                output.write(f'{name}={value}\n')
    print('Release preflight:', plan['tag'], 'publish=' + plan['publish'])


if __name__ == '__main__':
    main(sys.argv[1:])
