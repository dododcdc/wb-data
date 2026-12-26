#!/usr/bin/env bash
# WB-Data 单机生产备份脚本
#
# 默认按 docker/docker-compose.prod.yml 的容器与卷名备份：
#   1. MySQL 元数据库 wb_data（逻辑一致快照 wb_data.sql.gz）
#   2. Kestra PostgreSQL 数据库（自定义压缩格式 kestra.dump）
#   3. Kestra 本地存储卷（kestra-data.tar.gz）
#   4. Backend Git 仓库卷或目录（backend-repos.tar.gz）
#   5. 核心表行数清单 manifest.json（仅记录关键密钥的 SHA-256 指纹，绝不落盘明文密钥）
#   6. SHA256SUMS 完整性校验文件
#
# 用法示例：
#   scripts/ops/backup-prod.sh --output-dir /var/backups/wb-data
#   scripts/ops/backup-prod.sh --docker-context pc --mysql-container wb-data-mysql \
#     --kestra-pg-container wb-data-kestra-postgres --kestra-data-volume wb-data_kestra-data \
#     --repos-dir output/offline-live/repos --output-dir /tmp/wb-data-backup-drill
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
compose_project="wb-data-prod"
docker_context=""
env_file="$repo_root/docker/.env.prod"
output_base="$repo_root/output/backups"
mysql_container=""
mysql_db="wb_data"
kestra_pg_container=""
kestra_pg_user="kestra"
kestra_pg_db="kestra"
kestra_data_volume=""
repos_volume=""
repos_dir=""
helper_image="postgres:16-alpine"
retain_days=0
retain_min=3

usage() {
  cat <<'EOF'
用法: scripts/ops/backup-prod.sh [选项]

选项:
  --output-dir <dir>           备份输出根目录（默认: output/backups）
  --env-file <path>            .env.prod 路径，仅用于计算密钥指纹（默认: docker/.env.prod）
  --project <name>             Docker Compose 项目名（默认: wb-data-prod）
  --docker-context <name>      指定 docker --context（默认使用当前 context）
  --mysql-container <name>     覆盖 MySQL 容器名（默认: <project>-mysql-1）
  --mysql-db <name>            覆盖 MySQL 库名（默认: wb_data）
  --kestra-pg-container <name> 覆盖 Kestra Postgres 容器名（默认: <project>-kestra-postgres-1）
  --kestra-data-volume <name>  覆盖 Kestra 存储卷名（默认: <project>_kestra-data）
  --repos-volume <name>        覆盖 Backend Git 仓库卷名（默认: <project>_backend-repos）
  --repos-dir <path>           从宿主机目录打包 Git 仓库（替代 --repos-volume，适合 dev 演练）
  --helper-image <image>       用于打包 Docker 卷的镜像（默认: postgres:16-alpine）
  --retain-days <N>            备份成功后自动清理超过 N 天的旧备份目录（默认: 0 不清理）
  --retain-min <N>             清理时至少保留最近 N 份备份（默认: 3）
  -h, --help                   显示帮助
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --output-dir) output_base="$2"; shift 2 ;;
    --env-file) env_file="$2"; shift 2 ;;
    --project) compose_project="$2"; shift 2 ;;
    --docker-context) docker_context="$2"; shift 2 ;;
    --mysql-container) mysql_container="$2"; shift 2 ;;
    --mysql-db) mysql_db="$2"; shift 2 ;;
    --kestra-pg-container) kestra_pg_container="$2"; shift 2 ;;
    --kestra-data-volume) kestra_data_volume="$2"; shift 2 ;;
    --repos-volume) repos_volume="$2"; shift 2 ;;
    --repos-dir) repos_dir="$2"; shift 2 ;;
    --helper-image) helper_image="$2"; shift 2 ;;
    --retain-days) retain_days="$2"; shift 2 ;;
    --retain-min) retain_min="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage >&2; exit 1 ;;
  esac
done

mysql_container="${mysql_container:-${compose_project}-mysql-1}"
kestra_pg_container="${kestra_pg_container:-${compose_project}-kestra-postgres-1}"
kestra_data_volume="${kestra_data_volume:-${compose_project}_kestra-data}"
if [ -z "$repos_dir" ]; then
  repos_volume="${repos_volume:-${compose_project}_backend-repos}"
fi

docker_cmd=(docker)
if [ -n "$docker_context" ]; then
  docker_cmd+=(--context "$docker_context")
fi

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

sha256_str_prefix() {
  local val="$1"
  if [ -z "$val" ]; then
    echo ""
    return
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    printf '%s' "$val" | sha256sum | awk '{print substr($1, 1, 16)}'
  else
    printf '%s' "$val" | shasum -a 256 | awk '{print substr($1, 1, 16)}'
  fi
}

read_env_value() {
  local file="$1" key="$2"
  [ -f "$file" ] || return 0
  awk -F= -v k="$key" '
    $0 !~ /^[[:space:]]*#/ && $1 == k {
      sub(/^[^=]*=/, "", $0)
      gsub(/^["'\'']|["'\'']$/, "", $0)
      print $0
      exit
    }
  ' "$file"
}

timestamp="$(date -u +"%Y%m%dT%H%M%SZ")"
backup_dir="${output_base%/}/wb-data-backup-${timestamp}"
mkdir -p "$backup_dir"
chmod 700 "$backup_dir"

echo "==> 开始备份 WB-Data 到: $backup_dir"

echo "[1/5] 备份 MySQL 元数据库 ($mysql_container / $mysql_db)..."
"${docker_cmd[@]}" exec "$mysql_container" sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --quick --routines --triggers --hex-blob --set-gtid-purged=OFF "$1"' \
  _ "$mysql_db" | gzip -c > "$backup_dir/wb_data.sql.gz"

echo "[2/5] 备份 Kestra PostgreSQL ($kestra_pg_container / $kestra_pg_db)..."
"${docker_cmd[@]}" exec "$kestra_pg_container" \
  pg_dump -U "$kestra_pg_user" -d "$kestra_pg_db" -Fc > "$backup_dir/kestra.dump"

echo "[3/5] 备份 Kestra 本地存储卷 ($kestra_data_volume)..."
"${docker_cmd[@]}" run --rm \
  -v "${kestra_data_volume}:/src:ro" \
  "$helper_image" \
  tar -czf - -C /src . > "$backup_dir/kestra-data.tar.gz"

echo "[4/5] 备份 Backend Git 仓库..."
if [ -n "$repos_dir" ]; then
  if [ -d "$repos_dir" ]; then
    tar -czf "$backup_dir/backend-repos.tar.gz" -C "$repos_dir" .
  else
    echo "警告: 指定的 --repos-dir 不存在 ($repos_dir)，生成空归档" >&2
    tar -czf "$backup_dir/backend-repos.tar.gz" -T /dev/null
  fi
else
  "${docker_cmd[@]}" run --rm \
    -v "${repos_volume}:/src:ro" \
    "$helper_image" \
    tar -czf - -C /src . > "$backup_dir/backend-repos.tar.gz"
fi

echo "[5/5] 采集核心表精确行数并生成 manifest.json 与 SHA256SUMS..."
mysql_count() {
  local tbl="$1"
  local val
  val="$("${docker_cmd[@]}" exec "$mysql_container" sh -c \
    'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -Nse "SELECT COUNT(*) FROM \`'"$tbl"'\`;" "$1"' \
    _ "$mysql_db" 2>/dev/null | tr -d '[:space:]')" || val="-1"
  echo "${val:-0}"
}

pg_count() {
  local tbl="$1"
  "${docker_cmd[@]}" exec "$kestra_pg_container" \
    psql -U "$kestra_pg_user" -d "$kestra_pg_db" -tAc \
    "SELECT COUNT(*) FROM ${tbl};" 2>/dev/null | tr -d '[:space:]' || echo "-1"
}

cnt_users="$(mysql_count wb_user)"
cnt_groups="$(mysql_count wb_project_group)"
cnt_datasources="$(mysql_count datasource)"
cnt_query_history="$(mysql_count wb_query_history)"
cnt_alert_channels="$(mysql_count wb_alert_channel)"
cnt_alert_rules="$(mysql_count wb_alert_rule)"
cnt_flyway="$(mysql_count flyway_schema_history)"
flyway_latest="$("${docker_cmd[@]}" exec "$mysql_container" sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -Nse "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank DESC LIMIT 1;" "$1"' \
  _ "$mysql_db" 2>/dev/null | tr -d '[:space:]')"

cnt_kestra_flows="$(pg_count flows)"
cnt_kestra_execs="$(pg_count executions)"

secret_key_fp="$(sha256_str_prefix "$(read_env_value "$env_file" WB_DATA_SECRET_KEY)")"
kestra_key_fp="$(sha256_str_prefix "$(read_env_value "$env_file" WB_DATA_KESTRA_ENCRYPTION_KEY)")"
git_sha="$(git -C "$repo_root" rev-parse --short HEAD 2>/dev/null || echo "unknown")"

cat > "$backup_dir/manifest.json" <<EOF
{
  "createdAtUtc": "${timestamp}",
  "gitCommit": "${git_sha}",
  "mysql": {
    "container": "${mysql_container}",
    "database": "${mysql_db}",
    "flywayLatestVersion": "${flyway_latest}",
    "counts": {
      "wb_user": ${cnt_users:-0},
      "wb_project_group": ${cnt_groups:-0},
      "datasource": ${cnt_datasources:-0},
      "wb_query_history": ${cnt_query_history:-0},
      "wb_alert_channel": ${cnt_alert_channels:-0},
      "wb_alert_rule": ${cnt_alert_rules:-0},
      "flyway_schema_history": ${cnt_flyway:-0}
    }
  },
  "kestraPostgres": {
    "container": "${kestra_pg_container}",
    "database": "${kestra_pg_db}",
    "counts": {
      "flows": ${cnt_kestra_flows:-0},
      "executions": ${cnt_kestra_execs:-0}
    }
  },
  "keyFingerprintsSha256Prefix16": {
    "WB_DATA_SECRET_KEY": "${secret_key_fp}",
    "WB_DATA_KESTRA_ENCRYPTION_KEY": "${kestra_key_fp}"
  }
}
EOF

(
  cd "$backup_dir"
  : > SHA256SUMS
  for f in wb_data.sql.gz kestra.dump kestra-data.tar.gz backend-repos.tar.gz manifest.json; do
    printf '%s  %s\n' "$(sha256_file "$f")" "$f" >> SHA256SUMS
  done
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum -c SHA256SUMS >/dev/null
  else
    shasum -a 256 -c SHA256SUMS >/dev/null
  fi
)

ls -lh "$backup_dir"
echo "==> 备份完成并通过 SHA256 校验: $backup_dir"

if [ "${retain_days}" -gt 0 ] 2>/dev/null; then
  echo "==> 检查旧备份留存策略（保留最近 ${retain_days} 天，且至少保留 ${retain_min} 份）..."
  python3 - "$output_base" "$retain_days" "$retain_min" <<'PY'
import os, shutil, sys, time

base_dir = sys.argv[1]
retain_days = int(sys.argv[2])
retain_min = max(1, int(sys.argv[3]))
cutoff = time.time() - retain_days * 86400

entries = []
for name in os.listdir(base_dir):
    if not name.startswith("wb-data-backup-"):
        continue
    full = os.path.join(base_dir, name)
    if os.path.isdir(full):
        entries.append((os.path.getmtime(full), full, name))

entries.sort(key=lambda item: item[0], reverse=True)
pruned = 0
for idx, (mtime, full, name) in enumerate(entries):
    if idx < retain_min:
        continue
    if mtime < cutoff:
        shutil.rmtree(full)
        print(f"    已清理过期备份: {name}")
        pruned += 1

print(f"    当前保留备份数: {len(entries) - pruned}（本次清理 {pruned} 份）")
PY
fi

echo "    提醒：密钥文件 docker/.env.prod 须单独加密异地保管，本备份包不含明文密钥。"
