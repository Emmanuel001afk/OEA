set -euo pipefail
cd /home/user/OEA
set -euo pipefail
for script in tools/laptop/*.sh; do bash -n "$script"; done