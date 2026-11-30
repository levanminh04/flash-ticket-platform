"""Render public maintenance config locally; no kubectl, network or credential access."""
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit


def render(inventory):
    image = inventory['frontendImage']
    if not re.fullmatch(r'ghcr\.io/levanminh04/flash-ticket-platform/frontend@sha256:[a-f0-9]{64}', image):
        raise ValueError('MAINTENANCE_IMAGE_DIGEST_REQUIRED')
    issuer = urlsplit(inventory['issuer'])
    if (issuer.scheme != 'https' or issuer.username or issuer.password or issuer.query or issuer.fragment
            or issuer.netloc != issuer.hostname or not re.fullmatch(r'/realms/[A-Za-z0-9._-]+', issuer.path)):
        raise ValueError('MAINTENANCE_CANONICAL_ISSUER_REQUIRED')
    hosts = (inventory['webHost'], issuer.hostname)
    for host in hosts:
        if not host or len(host) > 253 or not re.fullmatch(r'[a-z0-9]+(?:[.-][a-z0-9]+)*', host):
            raise ValueError('MAINTENANCE_HOST_INVALID')
    if hosts[0] == hosts[1]:
        raise ValueError('MAINTENANCE_HOSTS_MUST_DIFFER')
    replacements = {'__FRONTEND_IMAGE__': image, '__WEB_HOST__': hosts[0], '__AUTH_HOST__': hosts[1],
                    '__DISCOVERY_PATH__': issuer.path + '/.well-known/openid-configuration',
                    '__CERTS_PATH__': issuer.path + '/protocol/openid-connect/certs'}
    document = Path(__file__).with_name('maintenance.yaml').read_text(encoding='utf-8')
    for key, value in replacements.items():
        document = document.replace(key, value)
    return document


def main():
    try:
        inventory, output = map(Path, sys.argv[1:])
        document = render(json.loads(inventory.read_text(encoding='utf-8')))
        # Output is a local artifact, not an apply or approval to start maintenance.
        with output.open('x', encoding='utf-8') as handle:
            handle.write(document)
    except (OSError, ValueError, KeyError, TypeError):
        print('MAINTENANCE_RENDER_REJECTED', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
