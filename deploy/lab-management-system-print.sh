#!/bin/sh
# Usage: lab-management-system-print.sh <DOCKER_USERNAME> <DOCKER_PASSWORD> [VERSION]
#
# 由 .github/workflows/ci.yml 的 deploy job 远程调用:
#   ssh deploy@vps -- cd /home/deploy/lab-management-system-print
#                    && sh lab-management-system-print.sh $DOCKER_USERNAME $DOCKER_PASSWORD $VERSION
#
# VERSION 默认是 latest。tag-based deploy 时显式传 tag 名（v0.x.y-YYYYMMDD）。
# CI 同时 push :latest + :<tag> 两份镜像,回滚只要手动指定旧 tag 再跑一次本脚本。
#
# 与姊妹仓 lab-management-system-rules.sh 的差异:
#   - 运行时 springboot 家族形态 fat jar（temurin 21-jre-jammy + java -jar）
#   - env 契约 4 key = .env.example 全集（SERVER_PORT + LAB_JWT_SECRET +
#     LAB_JWT_ISSUER + LAB_CORS_ALLOWED_ORIGINS）。无 PG 面——无状态纯渲染器，
#     不连库不存档；CORS 白名单=react/vue/angular SPA 浏览器直连（SPA 直连批
#     2026-12-03；angular origin 2026-12-07 追加，镜像 8a63d0d 语义）。
#   - 探针打 /actuator/health（家族统一姿态；SecurityConfig permitAll）
#
# 【双源一致性】LAB_JWT_SECRET：nextjs（lab-nextjs 代理签发服务 token）与
# print（本仓验签）必须同值——print.env 与 nextjs 的 lab.env 来源不同：
#   · print 侧 = GitHub secret LAB_JWT_SECRET 经 CI envs 转发（本脚本
#     fail-fast/自举；2026-12-03 灌入值 = VPS lab.env 真值，同源 by construction）
#   · nextjs 侧 = /home/deploy/lab-management-system-nextjs/lab.env 现值
# 不一致时：nextjs 签发的 token print 验签必败 → 报告预览代理 502。
# 每次改 LAB_JWT_SECRET 后人工比对：
#   grep '^LAB_JWT_SECRET=' /home/deploy/lab-management-system-nextjs/lab.env \
#     /home/deploy/lab-management-system-print/print.env
#
# 前置: deploy 用户需在 docker 组中(sudo usermod -aG docker deploy)。
#        print.env 由本脚本首启自举（secret 类 key 必须由 CI secrets 转发）。

set -eu

USERNAME="${1:-}"
PASSWORD="${2:-}"
VERSION="${3:-latest}"
IMAGE="${USERNAME}/lab-management-system-print:${VERSION}"
BASE="/home/deploy/lab-management-system-print"
CONTAINER_NAME="lab-management-system-print"

NGINX_DOMAIN="${NGINX_DOMAIN:-lab-print.xiangru.uk}"
NGINX_CERT_BASENAME="${NGINX_CERT_BASENAME:-xiangru-uk}"

if [ -z "$USERNAME" ] || [ -z "$PASSWORD" ]; then
  echo "Usage: $0 <DOCKER_USERNAME> <DOCKER_PASSWORD> [VERSION]" >&2
  exit 2
fi

# print.env 自举: env 契约 = .env.example 全集 4 key（L0.5 deploy parity 比对基线）。
# secret 类缺转发 = fail fast（suite 硬规则 §1 纪律；textrpg v2.0.1 五键先例）。
if [ -z "${LAB_JWT_SECRET:-}" ]; then
  echo "ERROR: LAB_JWT_SECRET secret required (CI envs 转发;JWT 验签 ≥32 字节 fail-fast)" >&2
  exit 1
fi
if [ ! -f "$BASE/print.env" ]; then
  echo "→ bootstrapping $BASE/print.env from env secrets"
  umask 077
  {
    printf 'SERVER_PORT=5215\n'
    printf 'LAB_JWT_SECRET=%s\n' "$LAB_JWT_SECRET"
    printf 'LAB_JWT_ISSUER=lab-management-system\n'
    # lab-angular prod origin 2026-12-07 追加（print 渲染 SPA 直连批，X15 槽位）。
    printf 'LAB_CORS_ALLOWED_ORIGINS=https://lab-react.xiangru.uk,https://lab-vue.xiangru.uk,https://lab-angular.xiangru.uk\n'
  } > "$BASE/print.env"
  chown deploy:deploy "$BASE/print.env" 2>/dev/null || true
  chmod 600 "$BASE/print.env"
fi
if ! grep -q '^SERVER_PORT=..*' "$BASE/print.env"; then
  echo "ERROR: $BASE/print.env has no SERVER_PORT line" >&2
  exit 1
fi

# 存量 print.env 补键/占位值 reconcile（rules/go 同款：bootstrap 残留占位会让
# 容器起来即坏；扩键不同批=首航假红指纹，harness-textrpg v2.0.1 先例）
append_if_missing() {
  key="$1"; val="$2"
  if ! grep -q "^${key}=" "$BASE/print.env"; then
    echo "→ append ${key} to existing $BASE/print.env"
    umask 077
    printf '%s=%s\n' "$key" "$val" >> "$BASE/print.env"
  fi
}
append_if_missing SERVER_PORT '5215'
append_if_missing LAB_JWT_SECRET "$LAB_JWT_SECRET"
append_if_missing LAB_JWT_ISSUER 'lab-management-system'
append_if_missing LAB_CORS_ALLOWED_ORIGINS 'https://lab-react.xiangru.uk,https://lab-vue.xiangru.uk,https://lab-angular.xiangru.uk'

# 【LAB_JWT_SECRET 双源 reconcile（2026-12-16，rules prod 401 事故同构防复发）】
# print 验签必须跟随签发方 nextjs：rules 侧人工比对纪律已实付失效（GitHub
# secret 与 nextjs VPS lab.env 两独立随机值漂移）——本块每次 deploy 读 nextjs
# lab.env 真值逐字比对，不一致原位改写（容器随后重建即生效）；nextjs lab.env
# 缺失 = fail fast 禁兜底（ADR-0019）。rules 仓 56eb6c7 同款形状。
NEXTJS_LAB_ENV=/home/deploy/lab-management-system-nextjs/lab.env
if [ ! -f "$NEXTJS_LAB_ENV" ] || ! grep -q '^LAB_JWT_SECRET=..*' "$NEXTJS_LAB_ENV"; then
  echo "ERROR: $NEXTJS_LAB_ENV missing or has no LAB_JWT_SECRET line (nextjs 签发侧真源; reconcile 禁兜底)" >&2
  exit 1
fi
NEXTJS_JWT_SECRET=$(grep '^LAB_JWT_SECRET=' "$NEXTJS_LAB_ENV" | head -1 | cut -d= -f2-)
PRINT_JWT_SECRET=$(grep '^LAB_JWT_SECRET=' "$BASE/print.env" | head -1 | cut -d= -f2-)
if [ "$PRINT_JWT_SECRET" != "$NEXTJS_JWT_SECRET" ]; then
  echo "→ reconcile LAB_JWT_SECRET: print.env → nextjs lab.env 真值（签发/验签同源 by construction）"
  umask 077
  sed -i "s#^LAB_JWT_SECRET=.*#LAB_JWT_SECRET=${NEXTJS_JWT_SECRET}#" "$BASE/print.env"
else
  echo "→ LAB_JWT_SECRET 已与 nextjs lab.env 同值（reconcile no-op）"
fi

# origin 级无损追加（lab-nextjs 30cdb3d 同款形状）：lab 三前端都可跨源直连本服务，
# 存量 env-file 缺哪个 origin 就补哪个（不整值覆盖，运维手工 origin 保留）。
for cors_origin in "https://lab-react.xiangru.uk" \
                   "https://lab-vue.xiangru.uk" \
                   "https://lab-angular.xiangru.uk"; do
  if grep -q '^LAB_CORS_ALLOWED_ORIGINS=' "$BASE/print.env" && ! grep '^LAB_CORS_ALLOWED_ORIGINS=' "$BASE/print.env" | grep -qF "$cors_origin"; then
    sed -i "s#^\(LAB_CORS_ALLOWED_ORIGINS=.*\)#\1,${cors_origin}#" "$BASE/print.env"
    echo "→ reconcile LAB_CORS_ALLOWED_ORIGINS: 追加缺失 origin ${cors_origin}（origin 级，不整值覆盖）"
  fi
done

# nginx vhost 重渲染(每次 deploy 都跑,ADR-0018:容器端口变了 vhost 必须跟)。
# 模板每次都从 master 拉最新 —— VPS 本地老模板会渲染出老端口全家族 502(2026-09-03 事故)。
# ?v=$(date +%s) cache-buster：CDN/raw 缓存防在案（flutter 先例）。
NGINX_SITES_AVAILABLE="/etc/nginx/sites-available"
NGINX_SITES_ENABLED="/etc/nginx/sites-enabled"
NGINX_VHOST_FILE="${NGINX_SITES_AVAILABLE}/${NGINX_DOMAIN}"
NGINX_VHOST_LINK="${NGINX_SITES_ENABLED}/${NGINX_DOMAIN}"
NGINX_TEMPLATE="${BASE}/nginx-vps.conf.example"

echo "→ fetching nginx-vps.conf.example template (always fresh from master)"
curl -fsSL "https://raw.githubusercontent.com/zcqiand/lab-management-system-print/refs/heads/master/deploy/nginx-vps.conf.example?v=$(date +%s)" -o "${NGINX_TEMPLATE}"

# 渲染到临时文件 —— sed 顺序:cert 归一化规则必须排在 <domain>/YOUR_DOMAIN 通配之前
# (先替换 <domain> 会把 cert 路径占位符一并吃掉,2026-09-03 事故根因)。
TMP_VHOST="$(mktemp -t vpstpl.XXXXXX)"
sed \
  -e "s|/etc/nginx/ssl/<domain>\.crt|/etc/nginx/ssl/${NGINX_CERT_BASENAME}.cert|g" \
  -e "s|/etc/nginx/ssl/<domain>\.cert|/etc/nginx/ssl/${NGINX_CERT_BASENAME}.cert|g" \
  -e "s|/etc/nginx/ssl/<domain>\.key|/etc/nginx/ssl/${NGINX_CERT_BASENAME}.key|g" \
  -e "s|/etc/nginx/ssl/your-cert\.crt|/etc/nginx/ssl/${NGINX_CERT_BASENAME}.cert|g" \
  -e "s|/etc/nginx/ssl/your-cert\.cert|/etc/nginx/ssl/${NGINX_CERT_BASENAME}.cert|g" \
  -e "s|/etc/nginx/ssl/your-cert\.key|/etc/nginx/ssl/${NGINX_CERT_BASENAME}.key|g" \
  -e "s|<domain>|${NGINX_DOMAIN}|g" \
  -e "s|saas\.YOUR_DOMAIN|${NGINX_DOMAIN}|g" \
  -e "s|lab\.YOUR_DOMAIN|${NGINX_DOMAIN}|g" \
  "${NGINX_TEMPLATE}" > "${TMP_VHOST}"

if [ -e "${NGINX_VHOST_FILE}" ] && diff -q "${TMP_VHOST}" "${NGINX_VHOST_FILE}" >/dev/null 2>&1; then
  echo "→ nginx vhost ${NGINX_VHOST_FILE} unchanged, skip"
  rm -f "${TMP_VHOST}"
else
  echo "→ rendering nginx vhost ${NGINX_VHOST_FILE} (domain=${NGINX_DOMAIN} cert=${NGINX_CERT_BASENAME})"
  if [ -w "${NGINX_SITES_AVAILABLE}" ]; then
    cp "${TMP_VHOST}" "${NGINX_VHOST_FILE}"
  else
    sudo cp "${TMP_VHOST}" "${NGINX_VHOST_FILE}" \
      || { echo "ERROR: sudo cp ${NGINX_VHOST_FILE} failed"; rm -f "${TMP_VHOST}"; exit 1; }
  fi
  if [ -w "${NGINX_SITES_ENABLED}" ]; then
    ln -sf "${NGINX_VHOST_FILE}" "${NGINX_VHOST_LINK}"
  else
    sudo ln -sf "${NGINX_VHOST_FILE}" "${NGINX_VHOST_LINK}" \
      || { echo "ERROR: sudo ln ${NGINX_VHOST_LINK} failed"; rm -f "${TMP_VHOST}"; exit 1; }
  fi
  rm -f "${TMP_VHOST}"
  echo "→ nginx -t"
  sudo nginx -t
  echo "→ systemctl reload nginx"
  sudo systemctl reload nginx
  echo "✓ nginx reloaded"
fi

echo "→ image: $IMAGE"
echo "→ docker login"
printf '%s' "$PASSWORD" | docker login -u "$USERNAME" --password-stdin

echo "→ docker pull"
docker pull "$IMAGE"

echo "→ docker stop & rm $CONTAINER_NAME"
docker stop "$CONTAINER_NAME" 2>/dev/null || true
docker rm "$CONTAINER_NAME" 2>/dev/null || true

echo "→ docker run"
docker run -d \
  --name "$CONTAINER_NAME" \
  --restart unless-stopped \
  -p "127.0.0.1:5215:5215" \
  --env-file "$BASE/print.env" \
  "$IMAGE"

echo "→ docker image prune"
docker image prune -f

echo "→ docker ps"
docker ps --filter name="$CONTAINER_NAME"

# 健康检查: 直接 wget /actuator/health 探 200（真拉 GET，非 --spider）。
# 容器死亡提前终止循环, 立刻报失败。JVM+Spring 装配冷启动 @ 小 VPS（start-period 30s）。
i=0
while [ $i -lt 120 ]; do
  if wget --tries=1 --timeout=3 -q "http://127.0.0.1:5215/actuator/health" -O /dev/null 2>/dev/null; then
    echo "→ /actuator/health 200 (host 127.0.0.1:5215) after ${i}s"
    break
  fi
  if ! docker inspect --format='{{.State.Running}}' "$CONTAINER_NAME" 2>/dev/null | grep -q true; then
    echo "→ container not running, logs:"
    docker logs --tail 50 "$CONTAINER_NAME" 2>&1 || true
    exit 1
  fi
  i=$((i + 1))
  sleep 1
done
if [ "$i" -ge 120 ]; then
  echo "ERROR: health check timed out after 120s, logs:"
  docker logs --tail 50 "$CONTAINER_NAME" 2>&1 || true
  exit 1
fi

echo "✓ deploy complete: $NGINX_DOMAIN (https) → 127.0.0.1:5215"
