# Frontend GHCR — exact live artifact published and verified

## Result

Resolved the missing registry artifact without rebuilding or changing the production Deployment.

- Image: `ghcr.io/levanminh04/flash-ticket-platform/frontend@sha256:7dcd0c1887d47576a1a0aad9d941dfa9d41f5e2866559356e84e47386de57502`.
- Tag: `branding-20261129-b9f788ed6d99`.
- GHCR version ID: `1660606224`.
- Config: `sha256:ef07dd7a6e77d4aab205f3dc6ab4f370b28b16a49de2ecb5cd5cad41472b8983`; Linux/amd64.

## Cause and remediation

The branding release built locally, imported its image into K3s, then deployed its local manifest digest without publishing that artifact to GHCR. The normal CD workflow already builds/pushes before deployment; this release bypassed that workflow.

User explicitly requested fixing GHCR and approved GitHub package authentication. Initial API403 was caused by missing package scope; after user authorization, write:packages and package read access were verified. Credentials stayed in memory, never written into scripts, argv, artifacts or evidence.

`publish-exact.py` read the exact manifest/config/layers from ft0 containerd over pinned SSH, checked every content hash/descriptor size, and uploaded them to the existing GHCR package. Before publication the digest returned404. The branding tag was absent; no previous release tag was overwritten. Manifest PUT returned201 with the exact expected digest; downloaded manifest bytes were identical. Background task `by5i5pj78` exit0.

GitHub package API independently returned the exact digest/tag/version above.

## Verification

`verify-registry.py`, background `b3niont7m`, exit0:

- Anonymous registry access succeeded, without using the newly granted write credential.
- Manifest plus all11 blobs (config+10layers) were downloaded directly from GHCR/CDN and hashed; every hash and descriptor size matched. This check did not use runtime image cache.
- Target digest reference was absent from local Docker before verification.
- `docker pull --platform linux/amd64` succeeded; RepoDigests and image config ID matched the deployed artifact, OS/architecture matched.
- Docker may reuse existing layers; therefore this is not described as a fully empty Docker content store. Independent full HTTP downloads above prove registry content availability without local cache.

## Actual commands

```bash
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-30-frontend-ghcr/publish-exact.py
python -I D:/DATN/flash-ticket-platform/.superpowers/sdd/2026-11-30-frontend-ghcr/verify-registry.py
```

Audit artifacts: local task workspace `published.json` and `verified.json`.

## Scope and limits

No rebuild, frontend code modification, Deployment change, rollout, restart, worker image deletion, registry visibility change, old tag overwrite, Git commit or push. Existing worker offline copies remain valid; replacement nodes can now fetch the same digest from GHCR. This particular branding artifact is amd64 only; no arm64 artifact was fabricated. Future releases should use the existing build/push/deploy CD path rather than deploy unpublished local digests. No claim of a new CI guard implementation.
