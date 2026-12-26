#!/usr/bin/env bash
# WB-Data 单机生产宿主机与容器存活巡检告警脚本
#
# 巡检维度：
#   1. Docker Compose 核心容器运行状态与 healthcheck（mysql / kestra-postgres / kestra / backend / nginx / cloudflared）
#   2. Backend readiness 与 Nginx 本地探活
#   3. 可选公网入口探测（OPS_ALERT_PUBLIC_URL）
#   4. 磁盘空间水位（/ 及备份目录挂载点）
#   5. 最新备份新鲜度（检查最近一次含 SHA256SUMS 的成功备份时间）
#
# 支持渠道：FEISHU / WECOM / DINGTALK / WEBHOOK（带冷却期防骚扰 + 故障恢复通知）
#
# 用法：
#   scripts/ops/health-monitor.sh --config docker/.env.ops-alert
#   scripts/ops/health-monitor.sh --config docker/.env.ops-alert --test-alert
#   scripts/ops/health-monitor.sh --config docker/.env.ops-alert --notify-failure "每日备份失败" "详见 journalctl"
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
config_file="$repo_root/docker/.env.ops-alert"
project="wb-data-prod"
state_file=""
mode="check"
notify_title=""
notify_detail=""

usage() {
  cat <<'EOF'
用法: scripts/ops/health-monitor.sh [选项]

选项:
  --config <path>                        巡检告警配置文件（默认: docker/.env.ops-alert）
  --project <name>                       Docker Compose 项目名（默认: wb-data-prod）
  --state-file <path>                    去重状态文件路径（默认: <repo>/.ops-monitor-state.json）
  --test-alert                           发送一条测试告警消息并退出
  --notify-failure <title> <detail>      主动发送一条故障告警（例如供 systemd OnFailure 调用）
  -h, --help                             显示帮助
EOF
}

while [ $# -gt 0 ]; do
  case "$1" in
    --config) config_file="$2"; shift 2 ;;
    --project) project="$2"; shift 2 ;;
    --state-file) state_file="$2"; shift 2 ;;
    --test-alert) mode="test"; shift ;;
    --notify-failure)
      mode="notify"
      notify_title="${2:-WB-Data 运维任务失败}"
      notify_detail="${3:-请登录宿主机查看 systemd 日志}"
      shift 3
      ;;
    -h|--help) usage; exit 0 ;;
    *) echo "未知参数: $1" >&2; usage >&2; exit 1 ;;
  esac
done

state_file="${state_file:-$repo_root/.ops-monitor-state.json}"

read_cfg() {
  local key="$1" default_val="${2:-}"
  if [ ! -f "$config_file" ]; then
    printf '%s' "$default_val"
    return
  fi
  local val
  val="$(awk -F= -v k="$key" '
    $0 !~ /^[[:space:]]*#/ && $1 == k {
      sub(/^[^=]*=/, "", $0)
      gsub(/^[[:space:]]+|[[:space:]]+$/, "", $0)
      gsub(/^["'\'']|["'\'']$/, "", $0)
      print $0
      exit
    }
  ' "$config_file")"
  if [ -n "$val" ]; then
    printf '%s' "$val"
  else
    printf '%s' "$default_val"
  fi
}

channel_type="$(read_cfg OPS_ALERT_CHANNEL_TYPE FEISHU)"
webhook_url="$(read_cfg OPS_ALERT_WEBHOOK_URL "")"
webhook_secret="$(read_cfg OPS_ALERT_SECRET "")"
public_url="$(read_cfg OPS_ALERT_PUBLIC_URL "")"
disk_threshold="$(read_cfg OPS_ALERT_DISK_THRESHOLD 85)"
backup_dir="$(read_cfg OPS_ALERT_BACKUP_DIR "")"
backup_max_age_hours="$(read_cfg OPS_ALERT_BACKUP_MAX_AGE_HOURS 36)"
cooldown_minutes="$(read_cfg OPS_ALERT_COOLDOWN_MINUTES 60)"
host_label="$(read_cfg OPS_ALERT_HOST_LABEL "$(hostname)")"
now_str="$(date "+%Y-%m-%d %H:%M:%S %Z")"

send_notification() {
  local severity="$1"
  local title="$2"
  local body="$3"

  if [ -z "$webhook_url" ]; then
    echo "[health-monitor] 未配置 OPS_ALERT_WEBHOOK_URL，跳过外部推送。标题: $title" >&2
    return 0
  fi

  OPS_CHANNEL_TYPE="$channel_type" \
  OPS_WEBHOOK_URL="$webhook_url" \
  OPS_WEBHOOK_SECRET="$webhook_secret" \
  OPS_SEVERITY="$severity" \
  OPS_TITLE="$title" \
  OPS_BODY="$body" \
  OPS_HOST="$host_label" \
  OPS_TIME="$now_str" \
  python3 - <<'PY'
import base64, hashlib, hmac, json, os, sys, time, urllib.parse, urllib.request

channel = os.environ["OPS_CHANNEL_TYPE"].strip().upper()
url = os.environ["OPS_WEBHOOK_URL"].strip()
secret = os.environ.get("OPS_WEBHOOK_SECRET", "").strip()
severity = os.environ["OPS_SEVERITY"]
title = os.environ["OPS_TITLE"]
body = os.environ["OPS_BODY"]
host = os.environ["OPS_HOST"]
ts_str = os.environ["OPS_TIME"]

full_text = f"{title}\n宿主机: {host}\n时间: {ts_str}\n\n{body}"

if channel == "FEISHU":
    payload = {
        "msg_type": "text",
        "content": {"text": full_text},
    }
    if secret:
        ts = str(int(time.time()))
        string_to_sign = f"{ts}\n{secret}".encode("utf-8")
        sign = base64.b64encode(hmac.new(string_to_sign, b"", digestmod=hashlib.sha256).digest()).decode("utf-8")
        payload["timestamp"] = ts
        payload["sign"] = sign
elif channel == "WECOM":
    payload = {
        "msg_type": "markdown",
        "msgtype": "markdown",
        "markdown": {"content": f"**{title}**\n> 宿主机：{host}\n> 时间：{ts_str}\n\n{body}"},
    }
    payload.pop("msg_type", None)
elif channel == "DINGTALK":
    payload = {
        "msgtype": "markdown",
        "markdown": {
            "title": title,
            "text": f"### {title}\n- 宿主机：{host}\n- 时间：{ts_str}\n\n{body}",
        },
    }
    if secret:
        ts_ms = str(int(time.time() * 1000))
        string_to_sign = f"{ts_ms}\n{secret}".encode("utf-8")
        sign = urllib.parse.quote_plus(
            base64.b64encode(hmac.new(secret.encode("utf-8"), string_to_sign, digestmod=hashlib.sha256).digest()).decode("utf-8")
        )
        sep = "&" if "?" in url else "?"
        url = f"{url}{sep}timestamp={ts_ms}&sign={sign}"
else:
    payload = {
        "title": title,
        "severity": severity,
        "host": host,
        "timestamp": ts_str,
        "message": body,
    }

data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json; charset=utf-8"}, method="POST")
with urllib.request.urlopen(req, timeout=12) as resp:
    resp_text = resp.read().decode("utf-8", errors="replace")
    if resp.status < 200 or resp.status >= 300:
        raise RuntimeError(f"HTTP {resp.status}: {resp_text[:300]}")
    try:
        parsed = json.loads(resp_text)
        code = parsed.get("code", parsed.get("errcode", 0))
        if code not in (0, None):
            raise RuntimeError(f"Webhook returned error code={code}: {resp_text[:300]}")
    except json.JSONDecodeError:
        pass
print(f"[health-monitor] 已发送 {channel} 通知: {title}")
PY
}

if [ "$mode" = "test" ]; then
  if [ -z "$webhook_url" ]; then
    echo "[health-monitor] 错误: 未在 $config_file 中配置 OPS_ALERT_WEBHOOK_URL" >&2
    exit 1
  fi
  send_notification "INFO" "✅ [WB-Data 运维巡检测试]" "这是一条来自宿主机 ${host_label} 的运维巡检测试消息，说明容器/磁盘/备份告警通道已打通。"
  exit 0
fi

if [ "$mode" = "notify" ]; then
  send_notification "CRITICAL" "🔴 [WB-Data 运维告警] ${notify_title}" "${notify_detail}"
  exit 0
fi

issues=()

# 1. Core Docker containers
core_services=(mysql kestra-postgres kestra backend nginx)
if docker inspect "${project}-cloudflared-1" >/dev/null 2>&1; then
  core_services+=(cloudflared)
fi

for svc in "${core_services[@]}"; do
  cname="${project}-${svc}-1"
  if ! state_health="$(docker inspect --format '{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$cname" 2>/dev/null)"; then
    issues+=("容器缺失: ${cname}")
    continue
  fi
  c_status="${state_health%%|*}"
  c_health="${state_health##*|}"
  if [ "$c_status" != "running" ]; then
    issues+=("容器未运行: ${cname} (status=${c_status})")
  elif [ "$c_health" != "none" ] && [ "$c_health" != "healthy" ]; then
    issues+=("容器不健康: ${cname} (health=${c_health})")
  fi
done

# 2. Internal readiness probes
if ! docker exec "${project}-backend-1" curl -fsS --max-time 5 http://127.0.0.1:8080/actuator/health/readiness >/dev/null 2>&1; then
  issues+=("后端就绪探针失败: ${project}-backend-1 /actuator/health/readiness")
fi

# 3. Optional public endpoint probe
if [ -n "$public_url" ]; then
  if ! curl -fsS --max-time 10 "$public_url" >/dev/null 2>&1; then
    issues+=("公网入口不可达: ${public_url}")
  fi
fi

# 4. Disk space check
check_disk() {
  local target="$1" label="$2"
  [ -e "$target" ] || return 0
  local pct
  pct="$(df -P "$target" | awk 'NR==2 {gsub(/%/, "", $5); print $5}')"
  if [ -n "$pct" ] && [ "$pct" -ge "$disk_threshold" ] 2>/dev/null; then
    issues+=("磁盘空间不足: ${label} 使用率 ${pct}% >= 阈值 ${disk_threshold}%")
  fi
}
check_disk "/" "根分区(/)"
if [ -n "$backup_dir" ] && [ -d "$backup_dir" ]; then
  root_dev="$(df -P / | awk 'NR==2 {print $1}')"
  bk_dev="$(df -P "$backup_dir" | awk 'NR==2 {print $1}')"
  if [ "$root_dev" != "$bk_dev" ]; then
    check_disk "$backup_dir" "备份目录(${backup_dir})"
  fi
fi

# 5. Latest backup freshness check
if [ -n "$backup_dir" ]; then
  if [ ! -d "$backup_dir" ]; then
    issues+=("备份目录不存在: ${backup_dir}")
  else
    backup_check_msg="$(python3 - "$backup_dir" "$backup_max_age_hours" <<'PY'
import os, sys, time
bdir = sys.argv[1]
max_hours = float(sys.argv[2])
latest = None
for name in os.listdir(bdir):
    if not name.startswith("wb-data-backup-"):
        continue
    sums = os.path.join(bdir, name, "SHA256SUMS")
    if os.path.isfile(sums):
        mtime = os.path.getmtime(sums)
        if latest is None or mtime > latest[0]:
            latest = (mtime, name)
if latest is None:
    print(f"未找到有效备份（缺少含 SHA256SUMS 的 wb-data-backup-* 目录）")
else:
    age_h = (time.time() - latest[0]) / 3600.0
    if age_h > max_hours:
        print(f"最新备份已过期: {latest[1]} 距今 {age_h:.1f} 小时（阈值 {max_hours:.0f} 小时）")
PY
)"
    if [ -n "$backup_check_msg" ]; then
      issues+=("$backup_check_msg")
    fi
  fi
fi

# 6. Deduplication & notification decision
issues_joined=""
if [ "${#issues[@]}" -gt 0 ]; then
  issues_joined="$(printf -- '- %s\n' "${issues[@]}")"
fi

decision="$(OPS_STATE_FILE="$state_file" OPS_COOLDOWN_MIN="$cooldown_minutes" OPS_ISSUES="$issues_joined" python3 - <<'PY'
import hashlib, json, os, time

state_file = os.environ["OPS_STATE_FILE"]
cooldown_sec = int(os.environ["OPS_COOLDOWN_MIN"]) * 60
issues_text = os.environ["OPS_ISSUES"].strip()
now = int(time.time())

prev = {}
if os.path.isfile(state_file):
    try:
        with open(state_file, "r", encoding="utf-8") as f:
            prev = json.load(f)
    except Exception:
        prev = {}

prev_status = prev.get("status", "OK")
prev_hash = prev.get("issuesHash", "")
last_alert_at = int(prev.get("lastAlertAt", 0))

if not issues_text:
    next_state = {"status": "OK", "issuesHash": "", "lastAlertAt": 0, "updatedAt": now}
    action = "RECOVER" if prev_status == "ALERT" else "NONE"
else:
    cur_hash = hashlib.sha256(issues_text.encode("utf-8")).hexdigest()[:16]
    if prev_status != "ALERT" or cur_hash != prev_hash or (now - last_alert_at) >= cooldown_sec:
        action = "ALERT"
        next_state = {"status": "ALERT", "issuesHash": cur_hash, "lastAlertAt": now, "updatedAt": now}
    else:
        action = "SUPPRESSED"
        next_state = {"status": "ALERT", "issuesHash": cur_hash, "lastAlertAt": last_alert_at, "updatedAt": now}

os.makedirs(os.path.dirname(os.path.abspath(state_file)), exist_ok=True)
with open(state_file, "w", encoding="utf-8") as f:
    json.dump(next_state, f, ensure_ascii=False, indent=2)

print(action)
PY
)"

case "$decision" in
  ALERT)
    echo "[health-monitor] 发现异常，触发告警："
    printf '%s\n' "$issues_joined"
    send_notification "CRITICAL" "🔴 [WB-Data 运维告警] 发现 ${#issues[@]} 项异常" "$issues_joined"
    exit 1
    ;;
  SUPPRESSED)
    echo "[health-monitor] 异常持续中（冷却期内不重复推送）："
    printf '%s\n' "$issues_joined"
    exit 1
    ;;
  RECOVER)
    echo "[health-monitor] 所有巡检项已恢复正常，发送恢复通知。"
    send_notification "RECOVERY" "🟢 [WB-Data 运维恢复] 所有核心服务与巡检项已恢复正常" "全部容器健康、磁盘空间正常、备份新鲜度达标。"
    ;;
  NONE)
    echo "[health-monitor] OK (${now_str}) — 全部容器、磁盘及备份状态正常。"
    ;;
esac
