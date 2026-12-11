#!/bin/sh
# Deploys varelma.com (Cloudflare Pages project "varelma", production branch "master").
# Static files only: edit site/public directly, then run this. Needs `npx wrangler login` once.
# The setup guide at /docs/ is copied from docs/setup.html on each deploy.
# Rollback: Cloudflare dashboard > Pages > varelma > Deployments.
set -e
cd "$(dirname "$0")"
mkdir -p public/docs
cp ../docs/setup.html public/docs/index.html
npx -y wrangler@4 pages deploy public --project-name varelma --branch master \
  --commit-hash "$(git rev-parse --short HEAD)" --commit-message "$(git log -1 --format=%s)"
