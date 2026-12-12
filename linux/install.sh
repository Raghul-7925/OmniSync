#!/usr/bin/env bash
set -euo pipefail

APP_DIR="${HOME}/.local/share/omnisync"
BIN_LINK="${HOME}/.local/bin/omnisync"
DESKTOP_DIR="${HOME}/.local/share/applications"

echo "=== Installing OmniSync Desktop for Linux ==="
mkdir -p "${APP_DIR}" "${HOME}/.local/bin" "${DESKTOP_DIR}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

cp "${ROOT_DIR}/desktop/agent.py" "${APP_DIR}/agent.py"
cp "${ROOT_DIR}/desktop/omnisync.ico" "${APP_DIR}/omnisync.ico"
cp "${ROOT_DIR}/desktop/requirements.txt" "${APP_DIR}/requirements.txt"

python3 -m venv "${APP_DIR}/venv"
"${APP_DIR}/venv/bin/pip" install --upgrade pip
"${APP_DIR}/venv/bin/pip" install -r "${APP_DIR}/requirements.txt" customtkinter pyperclip pillow

cat > "${BIN_LINK}" << 'EOF'
#!/usr/bin/env bash
exec "${HOME}/.local/share/omnisync/venv/bin/python" "${HOME}/.local/share/omnisync/agent.py" "$@"
EOF
chmod +x "${BIN_LINK}"

sed "s|__EXEC__|${BIN_LINK}|g; s|__ICON__|${APP_DIR}/omnisync.ico|g" "${SCRIPT_DIR}/omnisync.desktop" > "${DESKTOP_DIR}/omnisync.desktop"
echo "Installed! Run 'omnisync' or launch OmniSync from your application menu."
