#!/usr/bin/env bash
# Render the configuration template once and restrict the generated file to its owner.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -f config/env.sh ]; then echo 'config/env.sh already exists; keeping it.'; exit 0; fi
umask 077
# Generate the requested number of random bytes as a single Base64 string.
random_b64() { head -c "$1" /dev/urandom | base64 | tr -d '\n'; }
feature_key=$(random_b64 32)
local_password=$(random_b64 24)
sed -e "s|GENERATE_FEATURE_KEY|$feature_key|" -e "s|GENERATE_LOCAL_PASSWORD|$local_password|" config/env.sh.example > config/env.sh
echo 'Created config/env.sh. Edit the CLOUD_DB settings before starting.'
echo 'Database password and encryption key are in that file. Keep a secure backup.'
