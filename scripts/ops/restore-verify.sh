#!/usr/bin/env bash
# WB-Data 隔离恢复演练与完整性校验脚本
#
# 不触碰任何线上/开发运行中的容器或数据卷：
#   1. 校验 SHA256SUMS 与 tar.gz 归档完整性
#   2. 拉起临时隔离 MySQL 8.0 与 PostgreSQL 16 容器并导入 wb_data.sql.gz / kestra.dump
#   3. 逐表比对恢复后的精确行数与 manifest.json 是否完全一致
#   4. （可选）传入 --backend-jar 与 --secret-key 时，在临时端口启动后端校验 Flyway 迁移与 AES-256-GCM 凭据解密
#   5. 退出时自动清理所有临时容器与临时进程
#
# 用法示例：
#   scripts/ops/restore-verify.sh /var/backups/wb-data/wb-data-backup-20261226T041800Z
#   scripts/ops/restore-verify.sh <backup_dir> --docker-context pc \
#     --backend-jar wb-data-server/wb-data-backend/target/wb-data-backend-0.0.1-SNAPSHOT.jar \
#     --secret-key "<key>" --verify-datasource "4:11675:MYSQL"
set -euo pipefail

if [ $# -lt 1 ] || [ "$1" = "-h" ] || [ "$1" = "--help" ]; then
  cat <<'EOF'
用法: scripts/ops/restore-verify.sh <backup_dir> [选项]

选项:
  --docker-context <name>       指定 docker --context
  --mysql-image <image>         临时 MySQL 镜像（默认: mysql:8.0）
  --pg-image <image>            临时 PostgreSQL 镜像（默认: postgres:16-alpine）
  --mysql-host <host>           宿主机访问临时 MySQL 映射端口的主机名（默认: 127.0.0.1；远端 context 如 omarchy.local 需显式指定）
  --backend-jar <path>          可选：启动临时后端 JAR 对恢复库校验 Flyway 与启动健康检查
  --spring-profile <profile>    可选：配合 --backend-jar 指定 Spring Profile（默认空，即生产模式）
  --secret-key <key>            配合 --backend-jar 使用的 WB_DATA_SECRET_KEY
  --verify-datasource <g:d:t>   可选：配合 --backend-jar 校验凭据解密（格式 groupId:dataSourceId:TYPE，例如 4:11675:MYSQL）
  --expect-decrypt-fail         可选：验证错误密钥时解密失败（用于密钥丢失演练）
EOF
  exit 0
fi

backup_dir="$1"
shift

docker_context=""
mysql_image="mysql:8.0"
pg_image="postgres:16-alpine"
mysql_host="127.0.0.1"
backend_jar=""
spring_profile=""
secret_key=""
verify_ds=""
expect_decrypt_fail="false"

while [ $# -gt 0 ]; do
  case "$1" in
    --docker-context) docker_context="$2"; shift 2 ;;
    --mysql-image) mysql_image="$2"; shift 2 ;;
    --pg-image) pg_image="$2"; shift 2 ;;
    --mysql-host) mysql_host="$2"; shift 2 ;;
    --backend-jar) backend_jar="$2"; shift 2 ;;
    --spring-profile) spring_profile="$2"; shift 2 ;;
    --secret-key) secret_key="$2"; shift 2 ;;
    --verify-datasource) verify_ds="$2"; shift 2 ;;
    --expect-decrypt-fail) expect_decrypt_fail="true"; shift 1 ;;
    *) echo "未知参数: $1" >&2; exit 1 ;;
  esac
done

[ -d "$backup_dir" ] || { echo "备份目录不存在: $backup_dir" >&2; exit 1; }
for req in wb_data.sql.gz kestra.dump kestra-data.tar.gz backend-repos.tar.gz manifest.json SHA256SUMS; do
  [ -f "$backup_dir/$req" ] || { echo "缺少备份文件: $backup_dir/$req" >&2; exit 1; }
done

docker_cmd=(docker)
if [ -n "$docker_context" ]; then
  docker_cmd+=(--context "$docker_context")
fi

run_id="$$-$(date +%s)"
tmp_mysql="wb-data-restore-mysql-${run_id}"
tmp_pg="wb-data-restore-pg-${run_id}"
tmp_backend_pid=""
tmp_backend_log=""
tmp_repos_dir=""

cleanup() {
  if [ -n "$tmp_backend_pid" ] && kill -0 "$tmp_backend_pid" 2>/dev/null; then
    kill "$tmp_backend_pid" 2>/dev/null || true
    for _ in $(seq 1 16); do
      kill -0 "$tmp_backend_pid" 2>/dev/null || break
      sleep 0.5
    done
    if kill -0 "$tmp_backend_pid" 2>/dev/null; then
      kill -9 "$tmp_backend_pid" 2>/dev/null || true
    fi
    wait "$tmp_backend_pid" 2>/dev/null || true
  fi
  [ -n "$tmp_backend_log" ] && rm -f "$tmp_backend_log" 2>/dev/null || true
  [ -n "$tmp_repos_dir" ] && rm -rf "$tmp_repos_dir" 2>/dev/null || true
  "${docker_cmd[@]}" rm -f "$tmp_mysql" "$tmp_pg" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "[1/5] 校验 SHA256SUMS..."
(
  cd "$backup_dir"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum -c SHA256SUMS
  else
    shasum -a 256 -c SHA256SUMS
  fi
)

echo "[2/5] 校验归档包可读性..."
tar -tzf "$backup_dir/kestra-data.tar.gz" >/dev/null
tar -tzf "$backup_dir/backend-repos.tar.gz" >/dev/null
echo "  ✓ kestra-data.tar.gz 与 backend-repos.tar.gz 归档完整"

echo "[3/5] 启动临时隔离 MySQL ($tmp_mysql) 与 PostgreSQL ($tmp_pg)..."
tmp_mysql_pwd="restore-drill-pwd"
tmp_pg_pwd="restore-drill-pg"

mysql_port_args=()
if [ -n "$backend_jar" ]; then
  mysql_port_args=(-p "0:3306")
fi

"${docker_cmd[@]}" run -d --name "$tmp_mysql" \
  "${mysql_port_args[@]}" \
  -e MYSQL_ROOT_PASSWORD="$tmp_mysql_pwd" \
  -e MYSQL_DATABASE=wb_data \
  "$mysql_image" \
  --character-set-server=utf8mb4 \
  --collation-server=utf8mb4_unicode_ci >/dev/null

"${docker_cmd[@]}" run -d --name "$tmp_pg" \
  -e POSTGRES_DB=kestra \
  -e POSTGRES_USER=kestra \
  -e POSTGRES_PASSWORD="$tmp_pg_pwd" \
  "$pg_image" >/dev/null

echo "  等待临时数据库就绪..."
for _ in $(seq 1 45); do
  if "${docker_cmd[@]}" exec "$tmp_mysql" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqladmin ping -h 127.0.0.1 -uroot --silent' >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
"${docker_cmd[@]}" exec "$tmp_mysql" sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqladmin ping -h 127.0.0.1 -uroot --silent' >/dev/null

for _ in $(seq 1 30); do
  if "${docker_cmd[@]}" exec "$tmp_pg" pg_isready -U kestra -d kestra >/dev/null 2>&1; then
    break
  fi
  sleep 1
done
"${docker_cmd[@]}" exec "$tmp_pg" pg_isready -U kestra -d kestra >/dev/null

echo "[4/5] 导入 wb_data.sql.gz 与 kestra.dump..."
t0="$(date +%s)"
gzip -dc "$backup_dir/wb_data.sql.gz" | "${docker_cmd[@]}" exec -i "$tmp_mysql" sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot wb_data'
t_mysql="$(( $(date +%s) - t0 ))"

t1="$(date +%s)"
cat "$backup_dir/kestra.dump" | "${docker_cmd[@]}" exec -i "$tmp_pg" \
  pg_restore -U kestra -d kestra --no-owner --no-privileges
t_pg="$(( $(date +%s) - t1 ))"
echo "  ✓ MySQL 导入完成 (${t_mysql}s)，PostgreSQL 导入完成 (${t_pg}s)"

echo "[5/5] 逐表核对恢复行数与 manifest.json..."
manifest_val() {
  jq -r "$1" "$backup_dir/manifest.json"
}

assert_count() {
  local label="$1" expected="$2" actual="$3"
  if [ "$expected" != "$actual" ]; then
    echo "FAIL: ${label} 行数不匹配（manifest=${expected}, restored=${actual}）" >&2
    exit 1
  fi
  echo "  ✓ ${label} = ${actual}"
}

for tbl in wb_user wb_project_group datasource wb_query_history wb_alert_channel wb_alert_rule flyway_schema_history; do
  exp="$(manifest_val ".mysql.counts.${tbl}")"
  act="$("${docker_cmd[@]}" exec "$tmp_mysql" sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -Nse "SELECT COUNT(*) FROM \`'"$tbl"'\`;" wb_data' \
    | tr -d '[:space:]')"
  assert_count "mysql.${tbl}" "$exp" "$act"
done

for tbl in flows executions; do
  exp="$(manifest_val ".kestraPostgres.counts.${tbl}")"
  act="$("${docker_cmd[@]}" exec "$tmp_pg" psql -U kestra -d kestra -tAc "SELECT COUNT(*) FROM ${tbl};" | tr -d '[:space:]')"
  assert_count "kestra_pg.${tbl}" "$exp" "$act"
done

if [ -n "$backend_jar" ]; then
  [ -f "$backend_jar" ] || { echo "backend jar 不存在: $backend_jar" >&2; exit 1; }
  [ -n "$secret_key" ] || { echo "使用 --backend-jar 时必须传 --secret-key" >&2; exit 1; }

  mapped_port="$("${docker_cmd[@]}" port "$tmp_mysql" 3306/tcp | head -n 1 | awk -F: '{print $NF}')"
  tmp_port="$(( 18100 + ($$ % 500) ))"
  tmp_internal_token="restore-drill-internal-token-${run_id}"
  tmp_repos_dir="$(mktemp -d)"
  tmp_backend_log="$(mktemp)"
  repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

  echo "[附加校验] 启动临时后端实例 (port=${tmp_port}) 连接恢复库 (${mysql_host}:${mapped_port})..."
  (
    export SPRING_PROFILES_ACTIVE="$spring_profile"
    export SPRING_DATASOURCE_URL="jdbc:mysql://${mysql_host}:${mapped_port}/wb_data?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true"
    export DB_USERNAME="root"
    export DB_PASSWORD="$tmp_mysql_pwd"
    export WB_DATA_SECRET_KEY="$secret_key"
    export WB_DATA_TRANSFER_INTERNAL_TOKEN="$tmp_internal_token"
    export WB_DATA_PLUGIN_DIR="$repo_root/plugins"
    export WB_DATA_OFFLINE_REPO_BASE_DIR="$tmp_repos_dir"
    export WB_DATA_KESTRA_BASE_URL="http://127.0.0.1:1"
    export WB_DATA_KESTRA_USERNAME="drill"
    export WB_DATA_KESTRA_PASSWORD="drill"
    export WB_DATA_ALERT_ENABLED="false"
    export SERVER_PORT="$tmp_port"
    exec java -jar "$backend_jar"
  ) > "$tmp_backend_log" 2>&1 &
  tmp_backend_pid="$!"
  disown "$tmp_backend_pid" 2>/dev/null || true

  ready="false"
  for _ in $(seq 1 40); do
    if ! kill -0 "$tmp_backend_pid" 2>/dev/null; then
      echo "FAIL: 临时后端异常退出，日志尾部：" >&2
      tail -n 40 "$tmp_backend_log" >&2
      exit 1
    fi
    if curl -fsS "http://127.0.0.1:${tmp_port}/actuator/health/readiness" >/dev/null 2>&1; then
      ready="true"
      break
    fi
    sleep 1
  done
  if [ "$ready" != "true" ]; then
    echo "FAIL: 临时后端在 40s 内未就绪，日志尾部：" >&2
    tail -n 40 "$tmp_backend_log" >&2
    exit 1
  fi
  echo "  ✓ 临时后端启动并完成 Flyway 校验（/actuator/health/readiness = UP）"

  if [ -n "$verify_ds" ]; then
    IFS=: read -r g_id ds_id ds_type <<< "$verify_ds"
    http_code="$(curl -sS -o /dev/null -w '%{http_code}' \
      -X POST "http://127.0.0.1:${tmp_port}/api/v1/internal/offline/credentials/datasource" \
      -H "Content-Type: application/json" \
      -H "X-WB-Data-Internal-Token: ${tmp_internal_token}" \
      -d "{\"groupId\":${g_id},\"dataSourceId\":${ds_id},\"expectedType\":\"${ds_type}\"}")"
    if [ "$expect_decrypt_fail" = "true" ]; then
      if [ "$http_code" = "200" ]; then
        echo "FAIL: 预期错误密钥导致解密失败，但实际返回 200" >&2
        exit 1
      fi
      echo "  ✓ 错误密钥校验通过：凭据解密按预期拒绝 (HTTP ${http_code})"
    else
      if [ "$http_code" != "200" ]; then
        echo "FAIL: 恢复库数据源凭据解密失败 (HTTP ${http_code})" >&2
        exit 1
      fi
      echo "  ✓ 恢复库数据源凭据 AES-256-GCM 解密成功 (HTTP 200)"
    fi
  fi
fi

echo "==> 隔离恢复演练全部通过！"
