# PeopleMind AI frontend — build with Node 24, serve static files with nginx.
FROM node:24.22.3-alpine AS build
COPY --from=certs . /usr/local/share/ca-certificates/extra/
RUN cat /usr/local/share/ca-certificates/extra/*.crt > /tmp/extra-ca.pem 2>/dev/null || true
ENV NODE_EXTRA_CA_CERTS=/tmp/extra-ca.pem
WORKDIR /app
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY . .
RUN npm run build

FROM nginx:1.31.10-alpine
# nginx.conf is a template: the image's 20-envsubst-on-templates.sh renders it to /etc/nginx/conf.d/default.conf at
# start, substituting only PM_* variables (NGINX_ENVSUBST_FILTER) so nginx's own $variables stay untouched.
COPY nginx.conf /etc/nginx/templates/default.conf.template
ENV NGINX_ENVSUBST_FILTER=^PM_ \
    PM_DNS_RESOLVER=127.0.0.11 \
    PM_BACKEND_UPSTREAM=http://backend:8080
COPY nginx-security-headers.conf /etc/nginx/snippets/security-headers.conf
COPY --from=build /app/dist /usr/share/nginx/html
EXPOSE 80
HEALTHCHECK --interval=10s --timeout=3s --retries=10 CMD wget -q -O /dev/null http://127.0.0.1/healthz || exit 1
