#!/bin/sh
set -eu

LISTEN_PORT="${PORT:-80}"
CONF_PATH="/etc/nginx/conf.d/default.conf"

API_PROXY_BLOCK=""
if [ -n "${BACKEND_URL:-}" ]; then
    CLEAN_BACKEND="${BACKEND_URL%/}"
    BACKEND_HOST="$(printf '%s' "$CLEAN_BACKEND" | sed -E 's|^https?://([^/:]+).*|\1|')"
    API_PROXY_BLOCK=$(cat <<EOF
    location /api {
        proxy_pass ${CLEAN_BACKEND};
        proxy_ssl_server_name on;
        proxy_set_header Host ${BACKEND_HOST};
        proxy_set_header X-Real-IP \$remote_addr;
        proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto \$scheme;
    }

    location /uploads {
        proxy_pass ${CLEAN_BACKEND};
        proxy_ssl_server_name on;
        proxy_set_header Host ${BACKEND_HOST};
        proxy_set_header X-Real-IP \$remote_addr;
        proxy_set_header X-Forwarded-For \$proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto \$scheme;
    }
EOF
)
elif getent hosts backend >/dev/null 2>&1; then
    API_PROXY_BLOCK=$(cat <<'EOF'
    location /api {
        proxy_pass http://backend:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
EOF
)
fi

cat > "${CONF_PATH}" <<EOF
server {
    listen ${LISTEN_PORT};
    server_name _;
    root /usr/share/nginx/html;
    index index.html;

    location = /index.html {
        add_header Cache-Control "no-cache, no-store, must-revalidate";
        try_files \$uri =404;
    }

    # Handle React Router (SPA fallback)
    location / {
        try_files \$uri \$uri/ /index.html;
    }

${API_PROXY_BLOCK}

    # Gzip compression
    gzip on;
    gzip_vary on;
    gzip_min_length 1024;
    gzip_types text/plain text/css application/json application/javascript text/xml application/xml image/svg+xml;

    # Cache immutable hashed static assets
    location ~* \.(js|css|png|jpg|jpeg|gif|ico|svg|webp|woff|woff2)$ {
        expires 1y;
        add_header Cache-Control "public, immutable";
    }
}
EOF
