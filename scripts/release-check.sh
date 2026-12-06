#!/usr/bin/env bash
# Release check: runs against the local Firebase-like proxy (http://fastbite.localhost:8088
# and http://sandbox.fastbite.localhost:8088), covering guest, owner, cashier staff, legal pages,
# order calculation, cash payment, backoffice image fragments, bundle export/import, static assets,
# and verifies 0 logged template or server errors in both production and sandbox.
set -uo pipefail

# Another stack on the same machine (COMPOSE_PROJECT_NAME and FASTBITE_PROXY_PORT set) is checked on its own port
P="http://fastbite.localhost:${FASTBITE_PROXY_PORT:-8088}"
S="http://sandbox.fastbite.localhost:${FASTBITE_PROXY_PORT:-8088}"
T="check$RANDOM"
PASS="a-long-test-password-123"
JOBS_SECRET="${FASTBITE_JOBS_SECRET:-local-jobs-secret-for-docker-compose-only}"

# Resolve repo root before changing directory
ROOT=$(cd "$(dirname "$0")/.." && pwd)
DC="docker compose -f $ROOT/docker-compose.yml"

COLD=0
for arg in "$@"; do
  case "$arg" in
    --cold)
      COLD=1
      ;;
    -h|--help)
      echo "Usage: $0 [--cold]"
      echo "  --cold  Recreate production and sandbox containers to exercise cold starts before running check"
      exit 0
      ;;
    *)
      echo "Unknown option: $arg"
      echo "Usage: $0 [--cold]"
      exit 1
      ;;
  esac
done

PY=$(command -v python3 || command -v python || true)
if [ -z "$PY" ]; then
  echo "Release check requires Python (python3 or python) to read Mailpit links." >&2
  exit 2
fi

SINCE=$(date -u +%Y-%m-%dT%H:%M:%SZ)

if [ "$COLD" -eq 1 ]; then
  echo "== Recreating production and sandbox containers (--cold)..."
  $DC up -d --force-recreate production sandbox
  echo "Waiting for production and sandbox to answer through proxy..."
  WAIT_DEADLINE=$((SECONDS + 60))
  CONSECUTIVE=0
  while [ $SECONDS -lt $WAIT_DEADLINE ]; do
    PROD_BODY=$(curl -s -f "$P/legal/terms" || true)
    SAND_BODY=$(curl -s -f "$S/legal/terms" || true)
    if [ -n "$PROD_BODY" ] && ! echo "$PROD_BODY" | grep -qF '[Sandbox]' \
       && echo "$SAND_BODY" | grep -qF '[Sandbox]'; then
      CONSECUTIVE=$((CONSECUTIVE + 1))
      if [ "$CONSECUTIVE" -ge 3 ]; then
        break
      fi
    else
      CONSECUTIVE=0
    fi
    sleep 1
  done
fi

# Pre-flight check: ensure stack is running
PROD_STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$P/legal/terms" || true)
SAND_STATUS=$(curl -s -o /dev/null -w '%{http_code}' "$S/legal/terms" || true)
PROD_STATUS=${PROD_STATUS:-000}
SAND_STATUS=${SAND_STATUS:-000}
if [ "$PROD_STATUS" != "200" ] || [ "$SAND_STATUS" != "200" ]; then
  echo "Stack is not responding on $P and $S (production: $PROD_STATUS, sandbox: $SAND_STATUS)."
  echo "Start the stack with: docker compose up -d"
  exit 2
fi

# Work directory for cookies and temporary files, cleaned up on exit
WORK_DIR=$(mktemp -d -t fastbite-release-check-XXXXXX)
trap 'cd "$ROOT"; rm -rf "$WORK_DIR"' EXIT

# cd into WORK_DIR so relative filenames work portably across MSYS and Linux
cd "$WORK_DIR"

G="guest.cookies"
J="owner.cookies"
C="cashier.cookies"
BUNDLE="bundle.zip"
CART_OUT="cart.json"
GALLERY_OUT="gallery.html"
PROD_MENU_OUT="prod_menu.html"

TOTAL=0
FAILED=0

csrf() { grep -o 'name="_csrf"[^>]*value="[^"]*"' | head -1 | sed 's/.*value="//; s/"$//'; }
meta() { grep -o 'name="_csrf" content="[^"]*"\|name="csrf-token" content="[^"]*"' | head -1 | sed 's/.*content="//; s/"$//'; }
loc() { grep -i '^location:' | tr -d '\r' | sed 's/^[Ll]ocation: //'; }

record() {
  local code="$1"
  local expected="$2"
  local desc="$3"
  TOTAL=$((TOTAL + 1))
  local ok=0
  if [ "$code" = "$expected" ]; then
    ok=1
  elif [ "$expected" = "302" ] && [ "$code" = "303" ]; then
    ok=1
  fi
  if [ "$ok" -eq 1 ]; then
    printf '%-4s %s\n' "$code" "$desc"
  else
    printf '%-4s %s (FAILED, expected %s)\n' "$code" "$desc" "$expected"
    FAILED=$((FAILED + 1))
  fi
}

record_redirect() {
  local code="$1"
  local loc="$2"
  local expected_proxy="$3"
  local expected_path="$4"
  local desc="$5"
  TOTAL=$((TOTAL + 1))
  local ok=1
  if [ "$code" != "302" ] && [ "$code" != "303" ]; then
    ok=0
  fi
  if echo "$loc" | grep -qE '^https?://(production|sandbox)(:[0-9]+)?(/|$)|\.run\.app|:8080(/|$)'; then
    ok=0
  fi
  if ! [[ "$loc" =~ ^/ ]] && ! [[ "$loc" =~ ^$expected_proxy/ ]]; then
    ok=0
  fi
  if [ -n "$expected_path" ] && ! echo "$loc" | grep -qF "$expected_path"; then
    ok=0
  fi
  if [ "$ok" -eq 1 ]; then
    printf '%-4s %s (Location: %s)\n' "$code" "$desc" "$loc"
  else
    printf '%-4s %s (FAILED, Location: %s)\n' "${code:-000}" "$desc" "${loc:-(none)}"
    FAILED=$((FAILED + 1))
  fi
}

check_redirect() {
  local url="$1"
  local expected_proxy="$2"
  local expected_path="$3"
  local headers
  headers=$(curl -s -i "$url" | tr -d '\r')
  local code
  code=$(echo "$headers" | head -n 1 | awk '{print $2}')
  local location
  location=$(echo "$headers" | grep -i '^location:' | head -n 1 | sed 's/^[Ll]ocation: //')
  record_redirect "$code" "$location" "$expected_proxy" "$expected_path" "GET $url"
}

record_match() {
  local matched="$1"
  local desc="$2"
  TOTAL=$((TOTAL + 1))
  if [ "$matched" -eq 1 ]; then
    printf 'OK   %s\n' "$desc"
  else
    printf 'FAIL %s\n' "$desc"
    FAILED=$((FAILED + 1))
  fi
}

# Guest ticket polling: exercise the bounded wait and the ready state on every release check.
if node --test "$ROOT/fastbite/adapter-in/web/src/test/js/guest-ticket.test.js"; then
  record_match 1 "guest ticket polling script tests pass"
else
  record_match 0 "guest ticket polling script tests pass"
fi

check() {
  local cookie_jar="$1"
  local url="$2"
  local code
  code=$(curl -s -o /dev/null -w '%{http_code}' -b "$cookie_jar" -c "$cookie_jar" "$url" || true)
  record "${code:-000}" 200 "$url"
}

# Read only the verification token for a unique test address; never print message bodies or tokens.
verification_token() {
  "$PY" - "$1" <<'PYCODE'
import json, re, sys, time, urllib.parse, urllib.request
email = sys.argv[1]
for _ in range(15):
    try:
        q = urllib.parse.quote('to:' + email)
        search = json.load(urllib.request.urlopen('http://localhost:' + __import__('os').environ.get('FASTBITE_MAIL_UI_PORT', '8027') + '/api/v1/search?query=' + q, timeout=3))
        for item in search.get('messages', []):
            detail = json.load(urllib.request.urlopen('http://localhost:' + __import__('os').environ.get('FASTBITE_MAIL_UI_PORT', '8027') + '/api/v1/message/' + item['ID'], timeout=3))
            match = re.search(r'/verify-email\?token=([A-Za-z0-9_-]{43})', detail.get('Text', '') or '')
            if match:
                print(match.group(1)); sys.exit(0)
    except Exception:
        pass
    time.sleep(1)
sys.exit(1)
PYCODE
}

# Read reset links only for the unique throwaway address; never print a token or message body.
reset_token() {
  "$PY" - "$1" <<'PYCODE'
import json, re, sys, time, urllib.parse, urllib.request
for _ in range(15):
    try:
        query = urllib.parse.quote('to:' + sys.argv[1])
        search = json.load(urllib.request.urlopen('http://localhost:' + __import__('os').environ.get('FASTBITE_MAIL_UI_PORT', '8027') + '/api/v1/search?query=' + query, timeout=3))
        for item in search.get('messages', []):
            detail = json.load(urllib.request.urlopen('http://localhost:' + __import__('os').environ.get('FASTBITE_MAIL_UI_PORT', '8027') + '/api/v1/message/' + item['ID'], timeout=3))
            match = re.search(r'/reset-password\?token=([A-Za-z0-9_-]{43})', detail.get('Text', '') or '')
            if match:
                print(match.group(1)); sys.exit(0)
    except Exception:
        pass
    time.sleep(1)
sys.exit(1)
PYCODE
}

echo "== [0/6] Host header & redirect isolation"
# The long-lived demo location of the main local stack (read only). A fresh stack has none: its checks are skipped.
DEMO="${FASTBITE_CHECK_DEMO_TENANT:-cake}"
DEMO_PRESENT=0
[ "$(curl -s -o /dev/null -w '%{http_code}' "$S/$DEMO/menu")" = "200" ] && DEMO_PRESENT=1
[ "$DEMO_PRESENT" -eq 1 ] || echo "SKIP demo location $DEMO checks: it does not exist on this stack"
check_redirect "$P/owner/console" "$P" "/login"
[ "$DEMO_PRESENT" -eq 1 ] && check_redirect "$P/$DEMO/counter" "$P" "/$DEMO/login"
check_redirect "$S/owner/console" "$S" "/login"
[ "$DEMO_PRESENT" -eq 1 ] && check_redirect "$S/$DEMO/counter" "$S" "/$DEMO/login"

echo "== [1/6] Setting up $T: signup in production, cafe concept, cash payment in sandbox"
SIGNUP_HTML=$(curl -s -c "$J" -b "$J" "$P/signup")
TOKEN=$(echo "$SIGNUP_HTML" | csrf)
SIGNUP_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$P/signup" \
  --data-urlencode "_csrf=$TOKEN" \
  --data-urlencode "tenantId=$T" \
  --data-urlencode "username=${T}owner" \
  --data-urlencode "password=$PASS" \
  --data-urlencode "fullName=Release Owner" \
  --data-urlencode "email=${T}-wrong@example.test" \
  --data-urlencode "acceptTerms=true")
record "$SIGNUP_CODE" 302 "POST $P/signup (pending verification)"
PENDING_LOCATION=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.tenant_locations where tenant_id='$T'" 2>/dev/null | tr -d '\r')
[[ "$PENDING_LOCATION" == "0" ]] && PENDING_OK=1 || PENDING_OK=0
record_match "$PENDING_OK" "signup creates no location before verification"
OLD_VERIFY=$(verification_token "${T}-wrong@example.test" || true)
PENDING_LOGIN_HTML=$(curl -s -c "$J" -b "$J" "$P/login")
PENDING_LOGIN=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/login" --data-urlencode "_csrf=$(echo "$PENDING_LOGIN_HTML" | csrf)" --data-urlencode "username=${T}owner" --data-urlencode "password=$PASS")
[[ "$(echo "$PENDING_LOGIN" | loc)" == *"/signup/check-email"* ]] && PENDING_LOGIN_OK=1 || PENDING_LOGIN_OK=0
record_match "$PENDING_LOGIN_OK" "correct pending credentials return to check-email, not the console"
CHECK_EMAIL_HTML=$(curl -s -c "$J" -b "$J" "$P/signup/check-email")
echo "$CHECK_EMAIL_HTML" | grep -qF "${T}-wrong@example.test" && CHECK_EMAIL_OK=1 || CHECK_EMAIL_OK=0
record_match "$CHECK_EMAIL_OK" "check-email page displays the full address"
CHANGE_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$P/signup/check-email/change" --data-urlencode "_csrf=$(echo "$CHECK_EMAIL_HTML" | csrf)" --data-urlencode "email=${T}@example.test")
record "$CHANGE_CODE" 302 "POST change signup email"
NEW_VERIFY=$(verification_token "${T}@example.test" || true)
OLD_VERIFY_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/verify-email?token=$OLD_VERIFY")
record "$OLD_VERIFY_CODE" 400 "previous verification link is invalid after correction"
VERIFY_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/verify-email?token=$NEW_VERIFY")
record "$VERIFY_CODE" 302 "verify corrected signup address"
VERIFY_AGAIN=$(curl -s -o /dev/null -w '%{http_code}' "$P/verify-email?token=$NEW_VERIFY")
record "$VERIFY_AGAIN" 302 "verification link remains idempotent after success"
TERMS_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.legal_acceptances where username='${T}owner' and document='terms' and version <> ''" 2>/dev/null | tr -d '\r')
[[ "$TERMS_ROWS" == "1" ]] && TERMS_OK=1 || TERMS_OK=0
record_match "$TERMS_OK" "signup recorded the owner's acceptance of the terms, with its date and version"

# Turn only this run's freshly created owner into a legacy account to exercise migration at sign-in.
# The tenant, owner and verified address must all match before the update can touch a row.
LEGACY_ROWS=0
if [[ "$PENDING_OK" == "1" && ( "$SIGNUP_CODE" == "302" || "$SIGNUP_CODE" == "303" ) && ( "$VERIFY_CODE" == "302" || "$VERIFY_CODE" == "303" ) && "$NEW_VERIFY" =~ ^[A-Za-z0-9_-]{43}$ ]]; then
  LEGACY_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "WITH changed AS (UPDATE public.users SET email = NULL, email_verified_at = NULL WHERE username = '${T}owner' AND email = '${T}@example.test' AND email_verified_at IS NOT NULL AND EXISTS (SELECT 1 FROM public.tenant_locations WHERE tenant_id = '$T' AND owner_username = '${T}owner') RETURNING id) SELECT count(*) FROM changed" 2>/dev/null | tr -d '\r')
fi
[[ "$LEGACY_ROWS" == "1" ]] && LEGACY_FIXTURE_OK=1 || LEGACY_FIXTURE_OK=0
record_match "$LEGACY_FIXTURE_OK" "prepare this run's verified owner as a legacy owner"

LOGIN_HTML=$(curl -s -c "$J" -b "$J" "$P/login")
WRONG_LOGIN=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/login" --data-urlencode "_csrf=$(echo "$LOGIN_HTML" | csrf)" --data-urlencode "username=${T}owner" --data-urlencode "password=wrong-test-password")
[[ "$(echo "$WRONG_LOGIN" | loc)" == *"/login?error"* ]] && WRONG_LOGIN_OK=1 || WRONG_LOGIN_OK=0
record_match "$WRONG_LOGIN_OK" "wrong password gives the normal login error before the verification gate"
LOGIN_HTML=$(curl -s -c "$J" -b "$J" "$P/login")
TOKEN=$(echo "$LOGIN_HTML" | csrf)
LOGIN_RESP=$(curl -s -i -c "$J" -b "$J" "$P/login" \
  --data-urlencode "_csrf=$TOKEN" \
  --data-urlencode "username=${T}owner" \
  --data-urlencode "password=$PASS")
LOGIN_CODE=$(echo "$LOGIN_RESP" | head -n 1 | awk '{print $2}')
LOGIN_LOC=$(echo "$LOGIN_RESP" | loc)
record_redirect "$LOGIN_CODE" "$LOGIN_LOC" "$P" "/owner/console" "POST $P/login"

GATE_HEADERS=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/owner/console")
GATE_CODE=$(echo "$GATE_HEADERS" | head -n 1 | awk '{print $2}')
record_redirect "$GATE_CODE" "$(echo "$GATE_HEADERS" | loc)" "$P" "/owner/account/verify" "unverified existing owner is stopped at verification"
GATE_PAGE=$(curl -s -c "$J" -b "$J" "$P/owner/account/verify")
check "$J" "$P/legal/terms"
check "$J" "$P/verifactu/declaracion-responsable"
GATE_JSON=$(curl -s -o gated-api.json -w '%{http_code}' -c "$J" -b "$J" -H 'Accept: application/json' "$P/api/orders")
record "$GATE_JSON" 403 "unverified owner receives 403 from JSON API"
grep -q '"error"' gated-api.json && GATE_JSON_BODY_OK=1 || GATE_JSON_BODY_OK=0
record_match "$GATE_JSON_BODY_OK" "gated JSON API returns an error message"
LEGACY_EMAIL="${T}-legacy@example.test"
GATE_SUBMIT=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$P/owner/account/verify" --data-urlencode "_csrf=$(echo "$GATE_PAGE" | csrf)" --data-urlencode "email=$LEGACY_EMAIL")
record "$GATE_SUBMIT" 302 "existing owner requests email verification"
LEGACY_VERIFY=$(verification_token "$LEGACY_EMAIL" || true)
LEGACY_VERIFY_HEADERS=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/verify-email?token=$LEGACY_VERIFY")
record_redirect "$(echo "$LEGACY_VERIFY_HEADERS" | head -n 1 | awk '{print $2}')" "$(echo "$LEGACY_VERIFY_HEADERS" | loc)" "$P" "/owner/console" "existing owner verifies email while signed in"
LEGACY_REPLAY=$(curl -s -o /dev/null -w '%{http_code}' "$P/verify-email?token=$LEGACY_VERIFY")
record "$LEGACY_REPLAY" 302 "existing-owner verification link is idempotent"
check "$J" "$P/owner/console"

# A second browser must lose its owner session when the first changes the password.
J_OTHER="other-owner.cookies"
OTHER_LOGIN_HTML=$(curl -s -c "$J_OTHER" -b "$J_OTHER" "$P/login")
OTHER_LOGIN=$(curl -s -D - -o /dev/null -c "$J_OTHER" -b "$J_OTHER" "$P/login" --data-urlencode "_csrf=$(echo "$OTHER_LOGIN_HTML" | csrf)" --data-urlencode "username=$LEGACY_EMAIL" --data-urlencode "password=$PASS")
record_redirect "$(echo "$OTHER_LOGIN" | head -n 1 | awk '{print $2}')" "$(echo "$OTHER_LOGIN" | loc)" "$P" "/owner/console" "verified owner signs in by email from another browser"
PASSWORD_SETTINGS=$(curl -s -c "$J" -b "$J" "$P/owner/console?view=settings")
NEXT_PASS="another-long-test-password-456"
PASSWORD_RESULT=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/owner/account/password" --data-urlencode "_csrf=$(echo "$PASSWORD_SETTINGS" | csrf)" --data-urlencode "currentPassword=$PASS" --data-urlencode "password=$NEXT_PASS" --data-urlencode "confirmation=$NEXT_PASS")
record_redirect "$(echo "$PASSWORD_RESULT" | head -n 1 | awk '{print $2}')" "$(echo "$PASSWORD_RESULT" | loc)" "$P" "passwordChanged" "owner changes password"
check "$J" "$P/owner/console"
OTHER_AFTER=$(curl -s -D - -o /dev/null -c "$J_OTHER" -b "$J_OTHER" "$P/owner/console")
record_redirect "$(echo "$OTHER_AFTER" | head -n 1 | awk '{print $2}')" "$(echo "$OTHER_AFTER" | loc)" "$P" "/login" "password change ends the other owner's session"
OTHER_LOGIN_HTML=$(curl -s -c "$J_OTHER" -b "$J_OTHER" "$P/login")
OLD_PASS_LOGIN=$(curl -s -D - -o /dev/null -c "$J_OTHER" -b "$J_OTHER" "$P/login" --data-urlencode "_csrf=$(echo "$OTHER_LOGIN_HTML" | csrf)" --data-urlencode "username=${T}owner" --data-urlencode "password=$PASS")
[[ "$(echo "$OLD_PASS_LOGIN" | loc)" == *"/login?error"* ]] && OLD_PASS_REJECTED=1 || OLD_PASS_REJECTED=0
record_match "$OLD_PASS_REJECTED" "old owner password no longer signs in"
OTHER_LOGIN_HTML=$(curl -s -c "$J_OTHER" -b "$J_OTHER" "$P/login")
NEW_PASS_LOGIN=$(curl -s -D - -o /dev/null -c "$J_OTHER" -b "$J_OTHER" "$P/login" --data-urlencode "_csrf=$(echo "$OTHER_LOGIN_HTML" | csrf)" --data-urlencode "username=${T}owner" --data-urlencode "password=$NEXT_PASS")
record_redirect "$(echo "$NEW_PASS_LOGIN" | head -n 1 | awk '{print $2}')" "$(echo "$NEW_PASS_LOGIN" | loc)" "$P" "/owner/console" "new owner password signs in"
PASS="$NEXT_PASS"

# Recovery must give the same answer for a missing account and a verified account.
J_RECOVERY="recovery.cookies"
RECOVERY_HTML=$(curl -s -c "$J_RECOVERY" -b "$J_RECOVERY" "$P/forgot-password")
RECOVERY_CSRF=$(echo "$RECOVERY_HTML" | csrf)
UNKNOWN_RECOVERY=$(curl -s -o recovery-unknown.html -w '%{http_code}' -c "$J_RECOVERY" -b "$J_RECOVERY" "$P/forgot-password" --data-urlencode "_csrf=$RECOVERY_CSRF" --data-urlencode "identifier=${T}-missing@example.test")
RECOVERY_HTML=$(curl -s -c "$J_RECOVERY" -b "$J_RECOVERY" "$P/forgot-password")
KNOWN_RECOVERY=$(curl -s -o recovery-known.html -w '%{http_code}' -c "$J_RECOVERY" -b "$J_RECOVERY" "$P/forgot-password" --data-urlencode "_csrf=$(echo "$RECOVERY_HTML" | csrf)" --data-urlencode "identifier=${T}owner")
record "$UNKNOWN_RECOVERY" 200 "forgot-password response for unknown account"
record "$KNOWN_RECOVERY" 200 "forgot-password response for known account"
cmp -s recovery-unknown.html recovery-known.html && RECOVERY_SAME=1 || RECOVERY_SAME=0
record_match "$RECOVERY_SAME" "forgot-password answers do not reveal whether an account exists"
RESET_TOKEN=$(reset_token "$LEGACY_EMAIL" || true)
RESET_HTML=$(curl -s -c "$J_RECOVERY" -b "$J_RECOVERY" "$P/reset-password?token=$RESET_TOKEN")
RECOVERED_PASS="recovered-long-test-password-789"
RESET_RESPONSE=$(curl -s -D - -o /dev/null -c "$J_RECOVERY" -b "$J_RECOVERY" "$P/reset-password" --data-urlencode "_csrf=$(echo "$RESET_HTML" | csrf)" --data-urlencode "token=$RESET_TOKEN" --data-urlencode "password=$RECOVERED_PASS" --data-urlencode "confirmation=$RECOVERED_PASS")
record_redirect "$(echo "$RESET_RESPONSE" | head -n 1 | awk '{print $2}')" "$(echo "$RESET_RESPONSE" | loc)" "$P" "/login?reset" "owner resets forgotten password"
RESET_REUSE=$(curl -s -o /dev/null -w '%{http_code}' "$P/reset-password?token=$RESET_TOKEN")
record "$RESET_REUSE" 400 "password reset link cannot be reused"
for RESET_JAR in "$J" "$J_OTHER"; do
  RESET_SESSION=$(curl -s -D - -o /dev/null -c "$RESET_JAR" -b "$RESET_JAR" "$P/owner/console")
  record_redirect "$(echo "$RESET_SESSION" | head -n 1 | awk '{print $2}')" "$(echo "$RESET_SESSION" | loc)" "$P" "/login" "password reset ends an owner session"
done
RECOVERED_LOGIN_PAGE=$(curl -s -c "$J" -b "$J" "$P/login")
RECOVERED_LOGIN=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/login" --data-urlencode "_csrf=$(echo "$RECOVERED_LOGIN_PAGE" | csrf)" --data-urlencode "username=${T}owner" --data-urlencode "password=$RECOVERED_PASS")
record_redirect "$(echo "$RECOVERED_LOGIN" | head -n 1 | awk '{print $2}')" "$(echo "$RECOVERED_LOGIN" | loc)" "$P" "/owner/console" "owner signs in with recovered password"
PASS="$RECOVERED_PASS"

# Add a throwaway staff account in this run's production location and help with its password.
TEAM_PAGE=$(curl -s -c "$J" -b "$J" "$P/owner/console?view=team&location=$T")
TEAM_CSRF=$(echo "$TEAM_PAGE" | meta)
STAFF_USERNAME="${T}recoverstaff"
STAFF_CREATE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" -H "X-CSRF-TOKEN: $TEAM_CSRF" "$P/owner/locations/$T/users" --data-urlencode "username=$STAFF_USERNAME" --data-urlencode "fullName=Release Staff" --data-urlencode "password=$PASS" --data-urlencode "role=CASHIER")
record "$STAFF_CREATE" 200 "owner creates throwaway production staff account"
STAFF_ID=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "SELECT id FROM tenant_$T.users WHERE username = '$STAFF_USERNAME'" 2>/dev/null | tr -d '\r')
[[ "$STAFF_ID" =~ ^[0-9a-f-]{36}$ ]] && STAFF_ID_OK=1 || STAFF_ID_OK=0
record_match "$STAFF_ID_OK" "throwaway staff account exists"
STAFF_ACCOUNT_PAGE=$(curl -s -c "$J" -b "$J" "$P/owner/locations/$T/users/$STAFF_ID/account")
STAFF_PASS="staff-replacement-password-456"
STAFF_CHANGE=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/owner/locations/$T/users/$STAFF_ID/account/password" --data-urlencode "_csrf=$(echo "$STAFF_ACCOUNT_PAGE" | csrf)" --data-urlencode "password=$STAFF_PASS")
record_redirect "$(echo "$STAFF_CHANGE" | head -n 1 | awk '{print $2}')" "$(echo "$STAFF_CHANGE" | loc)" "$P" "/owner/locations/$T/users/$STAFF_ID/account?updated" "owner sets staff password"
J_STAFF="production-staff.cookies"
STAFF_LOGIN_PAGE=$(curl -s -c "$J_STAFF" -b "$J_STAFF" "$P/login?tenantId=$T")
STAFF_LOGIN=$(curl -s -D - -o /dev/null -c "$J_STAFF" -b "$J_STAFF" "$P/login?tenantId=$T" --data-urlencode "_csrf=$(echo "$STAFF_LOGIN_PAGE" | csrf)" --data-urlencode "username=$STAFF_USERNAME" --data-urlencode "password=$STAFF_PASS")
record_redirect "$(echo "$STAFF_LOGIN" | head -n 1 | awk '{print $2}')" "$(echo "$STAFF_LOGIN" | loc)" "$P" "/$T/menu" "staff signs in with the new password"

LINK_RESP=$(curl -s -D - -o /dev/null -c "$J" -b "$J" "$P/owner/sandbox?location=$T")
LINK=$(echo "$LINK_RESP" | loc)
if [[ "$LINK" =~ ^$S/link/enter ]]; then
  record_match 1 "GET $P/owner/sandbox (location starts with $S/link/enter)"
else
  record_match 0 "GET $P/owner/sandbox (expected location to start with $S/link/enter, got $LINK)"
fi

ENTER_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$LINK")
record "$ENTER_CODE" 302 "GET $LINK (enter sandbox)"

ST=$(curl -s -c "$J" -b "$J" "$S/owner/console?location=$T" | csrf)
ADOPT_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$S/owner/workspace/$T/setup" \
  --data-urlencode "_csrf=$ST" \
  -d "action=adopt&template=cafe&theme=cafe")
record "$ADOPT_CODE" 302 "POST $S/owner/workspace/$T/setup (adopt cafe)"

# Query product and price from sandbox DB
PRODUCT=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select id from tenant_$T.products order by id limit 1" 2>/dev/null | tr -d '\r')
if [ -n "$PRODUCT" ]; then
  record_match 1 "Query demo product from sandbox DB ($PRODUCT)"
  PRICE=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select price from tenant_$T.products where id='$PRODUCT'" 2>/dev/null | tr -d '\r')
else
  record_match 0 "Query demo product from sandbox DB (empty product list)"
  PRICE=""
fi

# Place cash order at counter if product found
TICKET=""
if [ -n "$PRODUCT" ]; then
  CT=$(curl -s -c "$J" -b "$J" "$S/$T/counter" | meta)
  ORDER_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" \
    -H "Content-Type: application/json" \
    -H "X-CSRF-TOKEN: $CT" \
    -H "Referer: $S/$T/counter" \
    -d "{\"items\":[{\"id\":\"l1\",\"itemId\":\"$PRODUCT\",\"quantity\":2,\"customizations\":[]}],\"paid\":true,\"paymentMethod\":\"CASH\",\"cashReceived\":50}" \
    "$S/counter/api/order")
  record "$ORDER_CODE" 200 "POST $S/counter/api/order (cash payment)"

  TICKET=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select id from tenant_$T.fiscal_tickets order by issued_local desc limit 1" 2>/dev/null | tr -d '\r')
  if [ -n "$TICKET" ]; then
    record_match 1 "Fiscal ticket created in sandbox DB ($TICKET)"
  else
    record_match 0 "Fiscal ticket created in sandbox DB (ticket ID was empty)"
  fi
fi

# Guest ticket links are bearer credentials: invalid and missing signatures reveal nothing.
if [ -n "$TICKET" ]; then
  BAD_TICKET_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$S/$T/ticket/$TICKET?s=v1.invalid")
  record "$BAD_TICKET_CODE" 404 "GET guest ticket with invalid signature"
  MISSING_TICKET_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$S/$T/ticket/$TICKET")
  record "$MISSING_TICKET_CODE" 404 "GET guest ticket without signature"
  curl -sS -D guest-ticket-private.headers -o /dev/null "$S/$T/ticket/$TICKET?s=v1.invalid"
  if grep -qi '^Cache-Control:.*\(no-store\|private\)' guest-ticket-private.headers; then
    record_match 1 "Guest ticket response is not publicly cacheable"
  else
    record_match 0 "Guest ticket response is not publicly cacheable"
  fi
fi

# Guest invoice requests require CSRF, even when the request targets a known ticket.
if [ -n "$TICKET" ]; then
  INVOICE_CSRF_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$S/$T/ticket/$TICKET/invoice?s=v1.invalid")
  record "$INVOICE_CSRF_CODE" 403 "POST guest invoice without CSRF"
  EMAIL_CSRF_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$S/$T/ticket/$TICKET/email?s=v1.invalid")
  record "$EMAIL_CSRF_CODE" 403 "POST guest ticket email without CSRF"
fi

echo "== [2/6] Team member & Cashier flow"
OWNER_CSRF=$(curl -s -c "$J" -b "$J" "$S/owner/console?view=team&location=$T" | meta)
ADD_STAFF_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" \
  -H "X-CSRF-TOKEN: $OWNER_CSRF" \
  -H "Referer: $S/owner/console?view=team&location=$T" \
  --data-urlencode "username=${T}cashier" \
  --data-urlencode "fullName=Cashier Staff" \
  --data-urlencode "password=$PASS" \
  --data-urlencode "role=CASHIER" \
  "$S/owner/locations/$T/users")
record "$ADD_STAFF_CODE" 200 "POST $S/owner/locations/$T/users (add cashier)"

CASHIER_LOGIN_CSRF=$(curl -s -c "$C" -b "$C" "$S/$T/login" | csrf)
CASHIER_LOGIN_RESP=$(curl -s -i -c "$C" -b "$C" \
  --data-urlencode "_csrf=$CASHIER_LOGIN_CSRF" \
  --data-urlencode "username=${T}cashier" \
  --data-urlencode "password=$PASS" \
  "$S/login?tenantId=$T")
CASHIER_AUTH_CODE=$(echo "$CASHIER_LOGIN_RESP" | head -n 1 | awk '{print $2}')
CASHIER_AUTH_LOC=$(echo "$CASHIER_LOGIN_RESP" | loc)
record_redirect "$CASHIER_AUTH_CODE" "$CASHIER_AUTH_LOC" "$S" "" "POST $S/login?tenantId=$T (cashier login)"

for path in "/$T/counter" "/$T/counter/tickets" "/$T/counter/day-report" "/$T/counter/api/cash" "/$T/dashboard"; do
  check "$C" "$S$path"
done
if [ -n "$TICKET" ]; then
  check "$C" "$S/$T/counter/tickets/$TICKET"
fi

# Cashiers can load the collection list, including online-paid takeaway orders.
PICKUP_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$C" -c "$C" -H "Referer: $S/$T/counter" "$S/counter/api/takeaway/orders")
record "$PICKUP_CODE" 200 "GET takeaway collection orders as cashier"

# The counter page loads its menu and tables from the counter catalog, which cashiers may read
for kind in products groups customizations tables; do
  CATALOG_OUT=$(curl -s -w '\n%{http_code}' -b "$C" -c "$C" -H "Referer: $S/$T/counter" "$S/counter/api/catalog/$kind" || true)
  record "$(echo "$CATALOG_OUT" | tail -n 1)" 200 "$S/counter/api/catalog/$kind (cashier, from $T's counter page)"
done
if echo "$(curl -s -b "$C" -c "$C" -H "Referer: $S/$T/counter" "$S/counter/api/catalog/products")" | grep -q '"id"'; then
  record_match 1 "Cashier's counter catalog lists $T's products"
else
  record_match 0 "Cashier's counter catalog lists $T's products"
fi
CASHIER_BO_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$C" -c "$C" -H "Referer: $S/$T/counter" "$S/api/backoffice/products" || true)
record "${CASHIER_BO_CODE:-000}" 403 "$S/api/backoffice/products (cashier still kept out of the back office)"

# Order completion & unpaid workflow checks
if [ -n "$PRODUCT" ]; then
  CASHIER_CT=$(curl -s -b "$C" -c "$C" "$S/$T/counter" | meta)
  DASH_CSRF=$(curl -s -b "$C" -c "$C" "$S/$T/dashboard" | meta)

  # 1. Unpaid order: moves through kitchen to DELIVERED (stays unpaid/delivered), then charges to COMPLETE
  UNPAID_ORDER_RESP=$(curl -s -b "$C" -c "$C" \
    -H "Content-Type: application/json" \
    -H "X-CSRF-TOKEN: $CASHIER_CT" \
    -H "Referer: $S/$T/counter" \
    -d "{\"items\":[{\"id\":\"l2\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"customizations\":[]}],\"paid\":false}" \
    "$S/counter/api/order")
  UNPAID_ORDER_ID=$(echo "$UNPAID_ORDER_RESP" | grep -o '"orderId":"[^"]*"' | sed 's/"orderId":"//; s/"$//')
  if [ -n "$UNPAID_ORDER_ID" ]; then
    record_match 1 "Counter unpaid order placed ($UNPAID_ORDER_ID)"
    # Kitchen moves: CREATED -> ACCEPTED -> PROCESSING -> DONE -> DELIVERED
    for step in 1 2 3 4; do
      curl -s -o /dev/null -X POST -b "$C" -c "$C" -H "X-CSRF-TOKEN: $DASH_CSRF" -H "Referer: $S/$T/dashboard" "$S/api/order/$UNPAID_ORDER_ID/next"
    done

    SERVED_STATUS=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select status from tenant_$T.orders where id='$UNPAID_ORDER_ID'" 2>/dev/null | tr -d '\r')
    if [ "$SERVED_STATUS" = "4" ]; then
      record_match 1 "Served unpaid order stays DELIVERED (status=4, awaiting payment)"
    else
      record_match 0 "Served unpaid order stays DELIVERED (expected status 4, got ${SERVED_STATUS:-empty})"
    fi

    # Cashier charges the served order via counter settle endpoint -> drops immediately into COMPLETE (status=5)
    SETTLE_PAYLOAD="{\"orderIds\":[\"$UNPAID_ORDER_ID\"],\"paymentMethod\":\"CASH\",\"cashReceived\":50,\"invoice\":null}"
    PAY_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST -b "$C" -c "$C" \
      -H "Content-Type: application/json" \
      -H "X-CSRF-TOKEN: $CASHIER_CT" \
      -H "Referer: $S/$T/counter" \
      -d "$SETTLE_PAYLOAD" \
      "$S/counter/api/settle")
    record "$PAY_CODE" 200 "POST $S/counter/api/settle (charge served unpaid order)"

    FINAL_STATUS=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select status from tenant_$T.orders where id='$UNPAID_ORDER_ID'" 2>/dev/null | tr -d '\r')
    if [ "$FINAL_STATUS" = "5" ]; then
      record_match 1 "Paid served order transitions to COMPLETE (status=5)"
    else
      record_match 0 "Paid served order transitions to COMPLETE (expected status 5, got ${FINAL_STATUS:-empty})"
    fi
  else
    record_match 0 "Counter unpaid order placed (order ID was empty)"
  fi

  # 2. Paid order: kitchen moves through to DELIVERED -> directly completes (Rule 1)
  PAID_ORDER_RESP=$(curl -s -b "$C" -c "$C" \
    -H "Content-Type: application/json" \
    -H "X-CSRF-TOKEN: $CASHIER_CT" \
    -H "Referer: $S/$T/counter" \
    -d "{\"items\":[{\"id\":\"l3\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"customizations\":[]}],\"paid\":true,\"paymentMethod\":\"CASH\",\"cashReceived\":50}" \
    "$S/counter/api/order")
  PAID_ORDER_ID=$(echo "$PAID_ORDER_RESP" | grep -o '"orderId":"[^"]*"' | sed 's/"orderId":"//; s/"$//')
  if [ -n "$PAID_ORDER_ID" ]; then
    record_match 1 "Counter paid order placed ($PAID_ORDER_ID)"
    # Kitchen moves: ACCEPTED -> PROCESSING -> DONE -> COMPLETE (direct upon delivery)
    for step in 1 2 3; do
      curl -s -o /dev/null -X POST -b "$C" -c "$C" -H "X-CSRF-TOKEN: $DASH_CSRF" -H "Referer: $S/$T/dashboard" "$S/api/order/$PAID_ORDER_ID/next"
    done

    PAID_SERVED_STATUS=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select status from tenant_$T.orders where id='$PAID_ORDER_ID'" 2>/dev/null | tr -d '\r')
    if [ "$PAID_SERVED_STATUS" = "5" ]; then
      record_match 1 "Paid order directly completes when marked served (status=5)"
    else
      record_match 0 "Paid order directly completes when marked served (expected status 5, got ${PAID_SERVED_STATUS:-empty})"
    fi
  else
    record_match 0 "Counter paid order placed (order ID was empty)"
  fi

  # 3. Manager dashboard order list API responds with 200 and includes orders
  DASH_LIST_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$C" -c "$C" \
    -H "Content-Type: application/json" \
    -H "X-CSRF-TOKEN: $DASH_CSRF" \
    -H "Referer: $S/$T/dashboard" \
    -X POST "$S/api/order")
  record "$DASH_LIST_CODE" 200 "POST $S/api/order (dashboard order list with table batching)"
fi

# Cashier limits: 403 on table QR codes
QR_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$C" -c "$C" "$S/$T/backoffice/tables/qr-codes")
record "$QR_CODE" 403 "GET $S/$T/backoffice/tables/qr-codes (cashier forbidden)"

echo "== [2.5/6] Trusted & Supervised table QR orders, switch, settle reset"
# 1. Get signed QR link as owner from backoffice QR codes page
QR_PAGE=$(curl -s -b "$J" -c "$J" "$S/$T/backoffice/tables/qr-codes")
QR_LINK=$(echo "$QR_PAGE" | grep -o 'data-url="[^"]*"' | head -1 | sed 's/data-url="//; s/"$//' | sed 's/&amp;/\&/g')
TABLE_ID=$(echo "$QR_LINK" | grep -o 'table=[^&]*' | sed 's/table=//')
if [ -n "$QR_LINK" ] && [ -n "$TABLE_ID" ]; then
  record_match 1 "Found signed QR link for table $TABLE_ID from QR codes page"
else
  record_match 0 "Could not find signed QR link in $S/$T/backoffice/tables/qr-codes"
fi

# 2. Guest visits signed QR link to bind session to table
QR_ENTER_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$G" -c "$G" "$QR_LINK")
record "$QR_ENTER_CODE" 200 "GET $QR_LINK (guest binds session to table)"

# 3. Table is supervised by default: guest places order -> status must be CREATED (0)
GUEST_MENU_CSRF=$(curl -s -b "$G" -c "$G" "$S/$T/menu" | meta)
ORDER1_OUT="table_order_1.json"
ORDER1_PAYLOAD="{\"items\":[{\"id\":\"tq1\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"price\":$PRICE}],\"customerName\":\"Table Guest\"}"
ORDER1_CODE=$(curl -s -o "$ORDER1_OUT" -w '%{http_code}' -b "$G" -c "$G" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $GUEST_MENU_CSRF" \
  -H "Referer: $S/$T/menu" \
  -d "$ORDER1_PAYLOAD" \
  "$S/$T/api/create-order")
record "$ORDER1_CODE" 200 "POST $S/$T/api/create-order (guest table order while supervised)"

ORDER1_ID=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select id from tenant_$T.orders where order_channel = 2 order by created_at desc limit 1" 2>/dev/null | tr -d '\r')
ORDER1_STATUS=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select status from tenant_$T.orders where id = '$ORDER1_ID'" 2>/dev/null | tr -d '\r')
if [ "$ORDER1_STATUS" = "0" ]; then
  record_match 1 "Supervised table QR order starts CREATED (status=0, order $ORDER1_ID)"
else
  record_match 0 "Supervised table QR order starts CREATED (expected 0, got ${ORDER1_STATUS:-empty})"
fi

# Order createdAt must be in restaurant-local time (Europe/Madrid), within 2 minutes of Madrid now
MADRID_TZ="Europe/Madrid"
if [ "$(TZ="$MADRID_TZ" date +%Z 2>/dev/null)" = "GMT" ] && [ ! -f /usr/share/zoneinfo/Europe/Madrid ]; then
  MADRID_TZ="CET-1CEST,M3.5.0,M10.5.0/3"
fi
ORDER1_CREATED_AT=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select created_at from tenant_$T.orders where id = '$ORDER1_ID'" 2>/dev/null | tr -d '\r')
MADRID_NOW_SEC=$(TZ="$MADRID_TZ" date +%s)
ORDER1_SEC=$(TZ="$MADRID_TZ" date -d "${ORDER1_CREATED_AT%.*}" +%s 2>/dev/null || date -d "${ORDER1_CREATED_AT%.*}" +%s 2>/dev/null || echo 0)
CREATED_DIFF=$(( MADRID_NOW_SEC - ORDER1_SEC ))
if [ "$CREATED_DIFF" -lt 0 ]; then CREATED_DIFF=$(( -CREATED_DIFF )); fi
if [ "$ORDER1_SEC" -gt 0 ] && [ "$CREATED_DIFF" -le 120 ]; then
  record_match 1 "Order createdAt ($ORDER1_CREATED_AT) is within 2 minutes of restaurant time (diff ${CREATED_DIFF}s)"
else
  record_match 0 "Order createdAt ($ORDER1_CREATED_AT) is within 2 minutes of restaurant time (diff ${CREATED_DIFF}s, now: $(TZ="$MADRID_TZ" date +'%Y-%m-%d %H:%M:%S'))"
fi

# 4. Cashier switches the table to trusted via counter API
CASHIER_COUNTER_CSRF=$(curl -s -b "$C" -c "$C" "$S/$T/counter" | meta)
SWITCH_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST -b "$C" -c "$C" \
  -H "X-CSRF-TOKEN: $CASHIER_COUNTER_CSRF" \
  -H "Referer: $S/$T/counter" \
  "$S/counter/api/tables/$TABLE_ID/qr-trusted?trusted=true")
record "$SWITCH_CODE" 200 "POST $S/counter/api/tables/$TABLE_ID/qr-trusted?trusted=true (cashier sets table trusted)"

TABLE_TRUSTED_DB=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select qr_trusted from tenant_$T.dining_tables where id = '$TABLE_ID'" 2>/dev/null | tr -d '\r')
if [ "$TABLE_TRUSTED_DB" = "t" ]; then
  record_match 1 "Table $TABLE_ID has qr_trusted=true in database"
else
  record_match 0 "Table $TABLE_ID has qr_trusted=true in database (got ${TABLE_TRUSTED_DB:-empty})"
fi

# 5. Guest places another QR order: while table is trusted -> status must be ACCEPTED (1)
ORDER2_OUT="table_order_2.json"
ORDER2_PAYLOAD="{\"items\":[{\"id\":\"tq2\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"price\":$PRICE}],\"customerName\":\"Table Guest\"}"
ORDER2_CODE=$(curl -s -o "$ORDER2_OUT" -w '%{http_code}' -b "$G" -c "$G" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $GUEST_MENU_CSRF" \
  -H "Referer: $S/$T/menu" \
  -d "$ORDER2_PAYLOAD" \
  "$S/$T/api/create-order")
record "$ORDER2_CODE" 200 "POST $S/$T/api/create-order (guest table order while trusted)"

ORDER2_ID=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select id from tenant_$T.orders where order_channel = 2 order by created_at desc limit 1" 2>/dev/null | tr -d '\r')
ORDER2_STATUS=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select status from tenant_$T.orders where id = '$ORDER2_ID'" 2>/dev/null | tr -d '\r')
if [ "$ORDER2_STATUS" = "1" ]; then
  record_match 1 "Trusted table QR order starts ACCEPTED (status=1, order $ORDER2_ID)"
else
  record_match 0 "Trusted table QR order starts ACCEPTED (expected 1, got ${ORDER2_STATUS:-empty})"
fi

# 6. Cashier charges the table at the counter: settles both orders
SETTLE_PAYLOAD="{\"orderIds\":[\"$ORDER1_ID\",\"$ORDER2_ID\"],\"paymentMethod\":\"CASH\",\"cashReceived\":50,\"invoice\":null}"
SETTLE_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST -b "$C" -c "$C" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $CASHIER_COUNTER_CSRF" \
  -H "Referer: $S/$T/counter" \
  -d "$SETTLE_PAYLOAD" \
  "$S/counter/api/settle")
record "$SETTLE_CODE" 200 "POST $S/counter/api/settle (settle table orders)"

# 7. Settle resets table override: qr_trusted must be null (back to restaurant default)
TABLE_RESET_DB=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select qr_trusted from tenant_$T.dining_tables where id = '$TABLE_ID'" 2>/dev/null | tr -d '\r')
if [ -z "$TABLE_RESET_DB" ]; then
  record_match 1 "Table override reset on settle (qr_trusted is null, back to default)"
else
  record_match 0 "Table override reset on settle (expected null/empty, got $TABLE_RESET_DB)"
fi

echo "== [3/6] Guest surfaces & Legal pages"
DEMO_PATHS=()
[ "$DEMO_PRESENT" -eq 1 ] && DEMO_PATHS=("/$DEMO/menu" "/$DEMO/allergens")
for path in "/$T/menu" "/$T/allergens" "${DEMO_PATHS[@]}" "/verifactu/declaracion-responsable"; do
  check "$G" "$S$path"
done
for lang in es en pt; do
  for path in /legal/notice /legal/privacy /legal/cookies /legal/terms /legal/data-processing "/$T/privacy"; do
    check "$G" "$S$path?lang=$lang"
  done
done
for path in /legal/terms "/$T/privacy"; do
  check "$G" "$P$path"
done

# Content negotiation and versioned static URLs must remain safe for the guest menu.
# --compressed writes decoded HTML for link discovery while saving real response headers.
curl -sS --compressed -H 'Accept-Encoding: gzip' -D guest-gzip.headers -o guest-gzip.html "$S/$T/menu"
if grep -qi '^Content-Encoding: *gzip' guest-gzip.headers && grep -qi '^Vary:.*Accept-Encoding' guest-gzip.headers; then
  record_match 1 "Guest menu HTML negotiates gzip with Vary"
else
  record_match 0 "Guest menu HTML negotiates gzip with Vary"
fi
if grep -qi '^Cache-Control:.*no-store' guest-gzip.headers; then
  record_match 1 "Guest menu HTML remains no-store"
else
  record_match 0 "Guest menu HTML remains no-store"
fi
curl -sS -H 'Accept-Encoding: gzip' -D css-gzip.headers -o /dev/null "$S/css/style.css"
if grep -qi '^Content-Encoding: *gzip' css-gzip.headers && grep -qi '^Vary:.*Accept-Encoding' css-gzip.headers; then
  record_match 1 "CSS negotiates gzip with Vary"
else
  record_match 0 "CSS negotiates gzip with Vary"
fi
HASHED_CSS=$(grep -oE '/css/[^" ?]+-[[:xdigit:]]{32}\.css' guest-gzip.html | head -1 || true)
HASHED_CODE=000
if [ -n "$HASHED_CSS" ]; then
  HASHED_CODE=$(curl -sS -D hashed-css.headers -o /dev/null -w '%{http_code}' "$S$HASHED_CSS")
fi
if [ "$HASHED_CODE" = 200 ] && grep -qi '^Cache-Control:.*immutable' hashed-css.headers 2>/dev/null; then
  record_match 1 "Versioned CSS loads with immutable caching"
else
  record_match 0 "Versioned CSS loads with immutable caching"
fi

# A new browser session cannot inspect another guest's ticket.
FRESH_TICKET_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$S/$T/api/guest-ticket")
record "$FRESH_TICKET_CODE" 404 "GET guest ticket status without an order session"

# Guest calculate cart: verify 200 and IVA/VAT mention
if [ -n "$PRODUCT" ] && [ -n "$PRICE" ]; then
  GT=$(curl -s -b "$G" -c "$G" "$S/$T/menu" | meta)
  CART_CODE=$(curl -s -o "$CART_OUT" -w '%{http_code}' -b "$G" -c "$G" \
    -H 'Content-Type: application/json' \
    -H "X-CSRF-TOKEN: $GT" \
    -d "[{\"id\":\"l1\",\"itemId\":\"$PRODUCT\",\"name\":\"x\",\"quantity\":2,\"customizations\":[],\"price\":$PRICE}]" \
    "$S/$T/api/calculate-cart")
  record "$CART_CODE" 200 "POST $S/$T/api/calculate-cart"
  if grep -q -E "IVA|VAT" "$CART_OUT" 2>/dev/null; then
    record_match 1 "Cart calculation contains IVA/VAT"
  else
    record_match 0 "Cart calculation contains IVA/VAT"
  fi

  # Guest online Stripe checkout (when STRIPE_SECRET_KEY is configured in sandbox container)
  SANDBOX_ID=$($DC ps -q sandbox 2>/dev/null || true)
  if [ -n "$SANDBOX_ID" ] && docker inspect "$SANDBOX_ID" --format '{{range .Config.Env}}{{println .}}{{end}}' 2>/dev/null | grep -qE '^STRIPE_SECRET_KEY=.+'; then
    GUEST_ORDER_OUT="guest_order.json"
    ORDER_PAYLOAD="{\"items\":[{\"id\":\"l1\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"price\":$PRICE}],\"customerName\":\"Release Check Guest\",\"paymentMethod\":\"stripe\"}"
    GUEST_ORDER_CODE=$(curl -s -o "$GUEST_ORDER_OUT" -w '%{http_code}' -b "$G" -c "$G" \
      -H 'Content-Type: application/json' \
      -H "X-CSRF-TOKEN: $GT" \
      -H "Referer: $S/$T/menu" \
      -d "$ORDER_PAYLOAD" \
      "$S/$T/api/create-order")
    record "$GUEST_ORDER_CODE" 200 "POST $S/$T/api/create-order (guest takeaway order)"

    # The live stream must flush a connected event promptly even if gzip is accepted.
    # The local proxy buffers streams like Firebase Hosting, so ask the sandbox container directly.
    SANDBOX_PORT=$($DC port sandbox 8080 2>/dev/null | tail -1 | sed 's/.*://')
    GUEST_SESSION=$(awk '$6 == "__session" {print $7}' "$G" | tail -1)
    curl -sN --max-time 2 -H 'Accept-Encoding: gzip' -H "Cookie: __session=$GUEST_SESSION" \
      -D live-order.headers -o live-order.events "http://localhost:$SANDBOX_PORT/$T/api/order-status/live" || true
    if grep -q 'event:connected' live-order.events 2>/dev/null && ! grep -qi '^Content-Encoding:' live-order.headers; then
      record_match 1 "Live order stream flushes promptly without compression"
    else
      record_match 0 "Live order stream flushes promptly without compression"
    fi

    # The guest's own unpaid order has no ticket yet.
    PENDING_TICKET=$(curl -s -b "$G" -c "$G" "$S/$T/api/guest-ticket")
    if [ "$PENDING_TICKET" = '{"state":"pending"}' ]; then
      record_match 1 "Guest ticket status is pending for unpaid order"
    else
      record_match 0 "Guest ticket status is pending for unpaid order"
    fi

    CHECKOUT_OUT="checkout_session.json"
    CHECKOUT_CODE=$(curl -s -o "$CHECKOUT_OUT" -w '%{http_code}' -b "$G" -c "$G" \
      -H 'Content-Type: application/json' \
      -H "X-CSRF-TOKEN: $GT" \
      -H "Referer: $S/$T/select-payment" \
      -d '{"tipPercent":10}' \
      "$S/$T/api/stripe/create-checkout-session")
    record "$CHECKOUT_CODE" 200 "POST $S/$T/api/stripe/create-checkout-session"
    if grep -q "checkout.stripe.com" "$CHECKOUT_OUT" 2>/dev/null; then
      record_match 1 "Stripe checkout URL returned (checkout.stripe.com)"
    else
      record_match 0 "Stripe checkout URL returned (expected checkout.stripe.com in response)"
    fi
  else
    echo "SKIP Guest online Stripe checkout (STRIPE_SECRET_KEY not set in sandbox container)"
  fi
fi

# Signed-in pages must not become public CDN entries.
curl -sS -b "$J" -D owner-private.headers -o /dev/null "$P/owner/console?location=$T"
if grep -qi '^Cache-Control:.*\(no-store\|private\)' owner-private.headers; then
  record_match 1 "Owner workspace is not publicly cacheable"
else
  record_match 0 "Owner workspace is not publicly cacheable"
fi
curl -sS -b "$C" -D counter-private.headers -o /dev/null "$S/$T/counter"
if grep -qi '^Cache-Control:.*\(no-store\|private\)' counter-private.headers; then
  record_match 1 "Counter is not publicly cacheable"
else
  record_match 0 "Counter is not publicly cacheable"
fi

# Production opening checklist: an owner can confirm and undo working alone.
OPENING_PAGE=$(curl -s -c "$J" -b "$J" "$P/owner/console?location=$T")
OPENING_CSRF=$(echo "$OPENING_PAGE" | meta)
ALONE_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$P/owner/workspace/$T/setup" --data-urlencode "_csrf=$OPENING_CSRF" -d 'action=work_alone')
record "$ALONE_CODE" 302 "owner confirms working alone"
TEAM_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$J" -b "$J" "$P/owner/workspace/$T/setup" --data-urlencode "_csrf=$OPENING_CSRF" -d 'action=work_with_team')
record "$TEAM_CODE" 302 "owner undoes working alone"

echo "== [4/6] Owner surfaces & Backoffice fragments"
for path in "/$T/counter" "/$T/counter/tickets" "/$T/counter/day-report" "/$T/counter/api/cash" \
    "/$T/dashboard" "/$T/backoffice" \
    "/owner/console?location=$T" "/owner/console?view=locations" "/owner/console?view=team&location=$T" \
    "/owner/console?view=settings" "/owner/console?view=location-settings&location=$T"; do
  check "$J" "$S$path"
done
if [ -n "$TICKET" ]; then
  check "$J" "$S/$T/counter/tickets/$TICKET"
fi
# The counter page loads these without a restaurant in the URL; the browser's Referer names it
for fragment in categories products tables; do
  FRAGMENT_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" -H "Referer: $S/$T/counter" "$S/counter/fragments/$fragment" || true)
  record "${FRAGMENT_CODE:-000}" 200 "$S/counter/fragments/$fragment (from $T's counter page)"
done
for section in legal appearance payments backup advanced; do
  check "$J" "$S/owner/console?view=location-settings&section=$section&location=$T"
done

# Invalid legal form submission: assert 302 and flash draft preserved across redirect
LEGAL_PAGE=$(curl -s -b "$J" -c "$J" "$S/owner/console?view=location-settings&section=legal&location=$T")
LEGAL_CSRF=$(echo "$LEGAL_PAGE" | meta)
LEGAL_RESP=$(curl -s -D - -o /dev/null -b "$J" -c "$J" \
  -H "Referer: $S/owner/console?view=location-settings&section=legal&location=$T" \
  --data-urlencode "_csrf=$LEGAL_CSRF" \
  --data-urlencode "legalName=Test Invalid Cafe" \
  --data-urlencode "taxId=INVALID_NIF_999" \
  "$S/owner/workspace/$T/legal")
LEGAL_CODE=$(echo "$LEGAL_RESP" | head -n 1 | awk '{print $2}')
LEGAL_LOC=$(echo "$LEGAL_RESP" | loc)
record "${LEGAL_CODE:-000}" 302 "POST $S/owner/workspace/$T/legal (invalid tax ID redirect)"

if [[ "$LEGAL_LOC" =~ ^/ ]]; then
  LEGAL_LOC="$S$LEGAL_LOC"
fi
LEGAL_REDIRECT_PAGE=$(curl -s -b "$J" -c "$J" "$LEGAL_LOC")
if echo "$LEGAL_REDIRECT_PAGE" | grep -q "INVALID_NIF_999"; then
  record_match 1 "Invalid legal form draft preserved on redirect (INVALID_NIF_999)"
else
  record_match 0 "Invalid legal form draft preserved on redirect (INVALID_NIF_999 not found)"
fi

# Refused foral postal code (Bilbao 48001): assert redirect and TicketBAI error message
FORAL_CSRF=$(echo "$LEGAL_REDIRECT_PAGE" | meta)
FORAL_RESP=$(curl -s -D - -o /dev/null -b "$J" -c "$J" \
  -H "Referer: $S/owner/console?view=location-settings&section=legal&location=$T" \
  --data-urlencode "_csrf=$FORAL_CSRF" \
  --data-urlencode "postalCode=48001" \
  "$S/owner/workspace/$T/legal")
FORAL_CODE=$(echo "$FORAL_RESP" | head -n 1 | awk '{print $2}')
FORAL_LOC=$(echo "$FORAL_RESP" | loc)
record "${FORAL_CODE:-000}" 302 "POST $S/owner/workspace/$T/legal (refused foral postal code redirect)"

if [[ "$FORAL_LOC" =~ ^/ ]]; then
  FORAL_LOC="$S$FORAL_LOC"
fi
FORAL_PAGE=$(curl -s -b "$J" -c "$J" "$FORAL_LOC")
if echo "$FORAL_PAGE" | grep -q "TicketBAI"; then
  record_match 1 "Refused foral postal code shows TicketBAI explanation"
else
  record_match 0 "Refused foral postal code shows TicketBAI explanation"
fi

# Backoffice image gallery fragment: verify 200 and 'burgers' folder name
BT=$(curl -s -b "$J" -c "$J" "$S/$T/backoffice" | meta)
GALLERY_CODE=$(curl -s -o "$GALLERY_OUT" -w '%{http_code}' -b "$J" -c "$J" \
  -H 'Content-Type: application/json' \
  -H "X-CSRF-TOKEN: $BT" \
  -H "Referer: $S/$T/backoffice" \
  -d '{"type":"user","imagesByFolder":{"burgers":[{"url":"/user-images/x.png","name":"x.png"}]}}' \
  "$S/api/backoffice/fragments/image-gallery")
record "$GALLERY_CODE" 200 "POST $S/api/backoffice/fragments/image-gallery"
if grep -q "burgers" "$GALLERY_OUT" 2>/dev/null; then
  record_match 1 "Image gallery fragment contains folder 'burgers'"
else
  record_match 0 "Image gallery fragment contains folder 'burgers'"
fi

# Save restaurant settings with tableQrTrusted in sandbox
SETTINGS_SAVE_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X PUT -b "$J" -c "$J" \
  -H 'Content-Type: application/json' \
  -H "X-CSRF-TOKEN: $BT" \
  -H "Referer: $S/$T/backoffice" \
  -d '{"dineIn":true,"takeaway":true,"kdsYellowMinutes":5,"kdsRedMinutes":10,"tableQrTrusted":true}' \
  "$S/$T/api/backoffice/settings")
record "$SETTINGS_SAVE_CODE" 200 "PUT $S/$T/api/backoffice/settings (sandbox owner saves settings)"

echo "== [5/6] One-click promotion, undo, and production bundle export"
# 1. Preview promotion from sandbox
PROD_PROMOTE_CSRF=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=backup&location=$T" | meta)
PREVIEW_RESP=$(curl -s -w '\n%{http_code}' -X POST -b "$J" -c "$J" \
  -H "X-CSRF-TOKEN: $PROD_PROMOTE_CSRF" \
  "$P/owner/workspace/$T/promote/preview")
PREVIEW_CODE=$(echo "$PREVIEW_RESP" | tail -n 1)
PREVIEW_JSON=$(echo "$PREVIEW_RESP" | head -n -1)
record "$PREVIEW_CODE" 200 "POST $P/owner/workspace/$T/promote/preview"
PROMOTION_TOKEN=$(echo "$PREVIEW_JSON" | grep -o '"token":"[^"]*"' | head -1 | sed 's/"token":"//; s/"$//')

# Assert preview diff reports added products > 0
PROD_ADDED_COUNT=$(echo "$PREVIEW_JSON" | grep -o '"added":[0-9]*' | head -1 | sed 's/"added"://')
if [ -n "$PROD_ADDED_COUNT" ] && [ "$PROD_ADDED_COUNT" -gt 0 ]; then
  record_match 1 "Preview diff reports added products ($PROD_ADDED_COUNT)"
else
  record_match 0 "Preview diff reports added products (expected >0, got ${PROD_ADDED_COUNT:-0})"
fi

# 2. Confirm promotion
CONFIRM_RESP=$(curl -s -w '\n%{http_code}' -X POST -b "$J" -c "$J" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $PROD_PROMOTE_CSRF" \
  -d "{\"token\":\"$PROMOTION_TOKEN\"}" \
  "$P/owner/workspace/$T/promote/confirm")
CONFIRM_CODE=$(echo "$CONFIRM_RESP" | tail -n 1)
CONFIRM_JSON=$(echo "$CONFIRM_RESP" | head -n -1)
record "$CONFIRM_CODE" 200 "POST $P/owner/workspace/$T/promote/confirm"
PROMOTION_SNAPSHOT=$(echo "$CONFIRM_JSON" | grep -o '"snapshot":"[^"]*"' | head -1 | sed 's/"snapshot":"//; s/"$//')

# Assert snapshot is not publicly accessible via /user-images
if [ -n "$PROMOTION_SNAPSHOT" ]; then
  SNAPSHOT_PUBLIC_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/user-images/promotions/$T/$PROMOTION_SNAPSHOT" || true)
  record "$SNAPSHOT_PUBLIC_CODE" 404 "GET $P/user-images/promotions/$T/$PROMOTION_SNAPSHOT (snapshot not publicly served)"
fi

# Verify production products exist in database (> 0)
PROD_COUNT_AFTER_CONFIRM=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from tenant_$T.products" 2>/dev/null | tr -d '\r')
if [ -n "$PROD_COUNT_AFTER_CONFIRM" ] && [ "$PROD_COUNT_AFTER_CONFIRM" -gt 0 ]; then
  record_match 1 "Production has promoted products in database ($PROD_COUNT_AFTER_CONFIRM)"
else
  record_match 0 "Production has promoted products in database (expected >0, got ${PROD_COUNT_AFTER_CONFIRM:-0})"
fi

# Verify production menu now serves the promoted products
PROD_MENU_CODE=$(curl -s -o "$PROD_MENU_OUT" -w '%{http_code}' -b "$G" -c "$G" "$P/$T/menu")
record "$PROD_MENU_CODE" 200 "GET $P/$T/menu (after one-click promotion)"
if [ $(grep -c -i 'product' "$PROD_MENU_OUT" 2>/dev/null || echo 0) -gt 0 ]; then
  record_match 1 "Production menu contains promoted products"
else
  record_match 0 "Production menu contains promoted products"
fi

# 3. Undo promotion and verify catalog reset
UNDO_RESP=$(curl -s -w '\n%{http_code}' -X POST -b "$J" -c "$J" \
  -H "X-CSRF-TOKEN: $PROD_PROMOTE_CSRF" \
  "$P/owner/workspace/$T/promote/undo")
UNDO_CODE=$(echo "$UNDO_RESP" | tail -n 1)
record "$UNDO_CODE" 200 "POST $P/owner/workspace/$T/promote/undo"

PROD_PROD_COUNT=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from tenant_$T.products" 2>/dev/null | tr -d '\r')
if [ "$PROD_PROD_COUNT" = "0" ]; then
  record_match 1 "Undo promotion restored production menu (0 products)"
else
  record_match 0 "Undo promotion restored production menu (expected 0 products, got $PROD_PROD_COUNT)"
fi

# 4. Manual export & import fallback
EXPORT_CODE=$(curl -s -w '%{http_code}' -b "$J" -c "$J" \
  -o "$BUNDLE" \
  "$S/$T/api/backoffice/maintenance/export-production-bundle")
record "$EXPORT_CODE" 200 "GET $S/$T/api/backoffice/maintenance/export-production-bundle"

# Import bundle into production (using relative file path inside WORK_DIR)
PROD_CSRF=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=backup&location=$T" | meta)
IMPORT_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" \
  -H "X-CSRF-TOKEN: $PROD_CSRF" \
  -F "file=@$BUNDLE;type=application/zip" \
  "$P/$T/api/backoffice/maintenance/import-production-bundle")
record "$IMPORT_CODE" 200 "POST $P/$T/api/backoffice/maintenance/import-production-bundle"

# Verify production menu now serves the imported products
PROD_MENU_CODE2=$(curl -s -o "$PROD_MENU_OUT" -w '%{http_code}' -b "$G" -c "$G" "$P/$T/menu")
record "$PROD_MENU_CODE2" 200 "GET $P/$T/menu (after promotion bundle import)"
if [ $(grep -c -i 'product' "$PROD_MENU_OUT" 2>/dev/null || echo 0) -gt 0 ]; then
  record_match 1 "Production menu contains imported products"
else
  record_match 0 "Production menu contains imported products"
fi

# Verify @JsonCreator settings in the native image:
PROD_SETTINGS_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" "$P/$T/api/backoffice/settings")
record "$PROD_SETTINGS_CODE" 200 "GET $P/$T/api/backoffice/settings (production native image reads settings)"

PROD_TRUSTED_DB=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select table_qr_trusted from tenant_$T.restaurant_settings" 2>/dev/null | tr -d '\r')
if [ "$PROD_TRUSTED_DB" = "f" ] || [ "$PROD_TRUSTED_DB" = "t" ]; then
  record_match 1 "Production bundle restored RestaurantSettings via @JsonCreator into native image (table_qr_trusted=$PROD_TRUSTED_DB)"
else
  record_match 0 "Production bundle restored RestaurantSettings into native image (expected f or t, got ${PROD_TRUSTED_DB:-empty})"
fi

# Production fiscal issuer registration: saving a valid NIF records in production only
VF_NIF=$("$PY" -c 'import random; n=random.randint(10000000,99999999); print(f"{n:08d}"+"TRWAGMYFPDXBNJZSQVHLCKE"[n%23])')
PROD_LEGAL_PAGE=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=legal&location=$T")
PROD_LEGAL_CSRF=$(echo "$PROD_LEGAL_PAGE" | meta)
PROD_LEGAL_RESP=$(curl -s -D - -o /dev/null -b "$J" -c "$J" \
  -H "Referer: $P/owner/console?view=location-settings&section=legal&location=$T" \
  --data-urlencode "_csrf=$PROD_LEGAL_CSRF" \
  --data-urlencode "legalName=Test Release Cafe S.L." \
  --data-urlencode "tradeName=Release Cafe" \
  --data-urlencode "taxId=$VF_NIF" \
  --data-urlencode "addressLine=Calle Mayor 1" \
  --data-urlencode "postalCode=28013" \
  --data-urlencode "city=Madrid" \
  --data-urlencode "province=Madrid" \
  --data-urlencode "seriesPrefix=RC" \
  --data-urlencode "defaultVatRate=10" \
  "$P/owner/workspace/$T/legal")
PROD_LEGAL_CODE=$(echo "$PROD_LEGAL_RESP" | head -n 1 | awk '{print $2}')
record "${PROD_LEGAL_CODE:-000}" 302 "POST $P/owner/workspace/$T/legal (production valid fiscal profile save)"

PROD_ISSUER_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.fiscal_issuers where tenant_id='$T' and tax_id='$VF_NIF'" 2>/dev/null | tr -d '\r')
if [ "$PROD_ISSUER_ROWS" = "1" ]; then
  record_match 1 "fastbite_production.public.fiscal_issuers recorded $VF_NIF for $T"
else
  record_match 0 "fastbite_production.public.fiscal_issuers recorded $VF_NIF for $T (got: $PROD_ISSUER_ROWS)"
fi

SAND_ISSUER_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_sandbox -tAc "select count(*) from public.fiscal_issuers where tax_id='$VF_NIF'" 2>/dev/null | tr -d '\r')
if [ "$SAND_ISSUER_ROWS" = "0" ]; then
  record_match 1 "fastbite_sandbox.public.fiscal_issuers does not contain $VF_NIF"
else
  record_match 0 "fastbite_sandbox.public.fiscal_issuers does not contain $VF_NIF (got: $SAND_ISSUER_ROWS)"
fi

# VERI*FACTU authorisation gate (local digital-sign-mock): held before signing, open after webhook
DS_MOCK="http://127.0.0.1:${FASTBITE_DIGITALSIGN_MOCK_PORT:-8099}"
PROD_HELD_CT=$(curl -s -b "$J" -c "$J" "$P/$T/counter" | meta)
PROD_HELD_SALE=$(curl -s -w '\n%{http_code}' -b "$J" -c "$J" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $PROD_HELD_CT" \
  -H "Referer: $P/$T/counter" \
  -d "{\"items\":[{\"id\":\"p0\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"customizations\":[]}],\"paid\":true,\"paymentMethod\":\"CASH\",\"cashReceived\":50}" \
  "$P/counter/api/order")
PROD_HELD_CODE=$(echo "$PROD_HELD_SALE" | tail -n 1)
PROD_HELD_BODY=$(echo "$PROD_HELD_SALE" | head -n -1)
record "$PROD_HELD_CODE" 403 "POST $P/counter/api/order (blocked on hold before VERI*FACTU authorisation)"
if echo "$PROD_HELD_BODY" | grep -q 'VERIFACTU_AUTHORIZATION_REQUIRED'; then
  record_match 1 "Blocked production order returns VERIFACTU_AUTHORIZATION_REQUIRED"
else
  record_match 0 "Blocked production order returns VERIFACTU_AUTHORIZATION_REQUIRED"
fi

PROD_COUNTER_HELD=$(curl -s -H 'Accept-Language: es' -b "$J" -c "$J" "$P/$T/counter")
if grep -qF -- 'Este local no puede emitir tickets: falta la autorización VERI*FACTU' <<<"$PROD_COUNTER_HELD"; then
  record_match 1 "Held production counter page shows Spanish VERI*FACTU staff banner"
else
  record_match 0 "Held production counter page shows Spanish VERI*FACTU staff banner"
fi

PROD_KITCHEN_HELD=$(curl -s -H 'Accept-Language: es' -b "$J" -c "$J" "$P/$T/dashboard")
if grep -qF -- 'Este local no puede emitir tickets: falta la autorización VERI*FACTU' <<<"$PROD_KITCHEN_HELD"; then
  record_match 1 "Held production kitchen page shows Spanish VERI*FACTU staff banner"
else
  record_match 0 "Held production kitchen page shows Spanish VERI*FACTU staff banner"
fi

PROD_GUEST_HELD=$(curl -s -H 'Accept-Language: es' -b "$G" -c "$G" "$P/$T/menu")
if grep -qF -- 'El restaurante no admite pedidos ahora mismo' <<<"$PROD_GUEST_HELD" && ! grep -qF -- 'VERI*FACTU' <<<"$PROD_GUEST_HELD"; then
  record_match 1 "Held production guest menu shows neutral Spanish hold banner without VERI*FACTU jargon"
else
  record_match 0 "Held production guest menu shows neutral Spanish hold banner without VERI*FACTU jargon"
fi

PROD_OWNER_HELD=$(curl -s -H 'Accept-Language: es' -b "$J" -c "$J" "$P/owner/console?location=$T")
if grep -qF -- 'Este local está en pausa y no puede emitir tickets' <<<"$PROD_OWNER_HELD" && grep -qF -- '#opening-step-verifactu' <<<"$PROD_OWNER_HELD"; then
  record_match 1 "Held production owner workspace shows hold banner and link to VERI*FACTU step"
else
  record_match 0 "Held production owner workspace shows hold banner and link to VERI*FACTU step"
fi

HOLDS_NONADMIN_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" "$P/owner/platform/verifactu-holds")
record "$HOLDS_NONADMIN_CODE" 404 "GET $P/owner/platform/verifactu-holds (404 for non-admin owner)"

# VERI*FACTU test-environment refusal: a Digital Sign response with test=true must never become VALID in production
VF_CSRF=$(echo "$PROD_OWNER_HELD" | meta)
VF_TEST_START_RESP=$(curl -s -D - -o /dev/null -b "$J" -c "$J" \
  --data-urlencode "_csrf=$VF_CSRF" \
  "$P/owner/workspace/$T/verifactu/authorize")
VF_TEST_START_CODE=$(echo "$VF_TEST_START_RESP" | head -n 1 | awk '{print $2}')
record "${VF_TEST_START_CODE:-000}" 302 "POST $P/owner/workspace/$T/verifactu/authorize (first attempt to test refusal of test=true)"

VF_TEST_REQ_ID=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select digital_sign_request_id from public.verifactu_authorizations where nif='$VF_NIF' order by attempt desc limit 1" 2>/dev/null | tr -d '\r')
if [ -n "$VF_TEST_REQ_ID" ]; then
  VF_TEST_COMPLETE_RESP=$(curl -s -w '\n%{http_code}' -X POST -H 'Content-Type: application/json' -d '{"test":true}' "$DS_MOCK/_mock/complete/$VF_TEST_REQ_ID")
  VF_TEST_COMPLETE_CODE=$(echo "$VF_TEST_COMPLETE_RESP" | tail -n 1)
  record "${VF_TEST_COMPLETE_CODE:-000}" 200 "POST $DS_MOCK/_mock/complete/$VF_TEST_REQ_ID with test=true (mock fires HMAC webhook)"
else
  record_match 0 "VERI*FACTU test-refusal request created against local mock (request id was empty)"
fi

VF_TEST_STATUS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select status from public.verifactu_authorizations where digital_sign_request_id='$VF_TEST_REQ_ID'" 2>/dev/null | tr -d '\r')
if [ "$VF_TEST_STATUS" = "TEST_ENVIRONMENT" ]; then
  record_match 1 "VERI*FACTU authorisation with test=true is refused and marked TEST_ENVIRONMENT"
else
  record_match 0 "VERI*FACTU authorisation with test=true is refused and marked TEST_ENVIRONMENT (got: ${VF_TEST_STATUS:-empty})"
fi

VF_TEST_VALID_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.verifactu_authorizations where nif='$VF_NIF' and status='VALID'" 2>/dev/null | tr -d '\r')
if [ "$VF_TEST_VALID_ROWS" = "0" ]; then
  record_match 1 "No VALID VERI*FACTU authorisation exists after test=true refusal"
else
  record_match 0 "No VALID VERI*FACTU authorisation exists after test=true refusal (got: ${VF_TEST_VALID_ROWS:-empty})"
fi

PROD_OWNER_TEST_HELD=$(curl -s -H 'Accept-Language: es' -b "$J" -c "$J" "$P/owner/console?location=$T")
if grep -qF -- 'Firmada en el entorno de pruebas de Digital Sign; no vale para producción.' <<<"$PROD_OWNER_TEST_HELD"; then
  record_match 1 "Owner workspace shows plain Spanish hold reason for Digital Sign test environment"
else
  record_match 0 "Owner workspace shows plain Spanish hold reason for Digital Sign test environment"
fi

# Start VERI*FACTU signing against local digital-sign-mock and complete it via HMAC-signed webhook
VF_CSRF=$(echo "$PROD_OWNER_TEST_HELD" | meta)
VF_START_RESP=$(curl -s -D - -o /dev/null -b "$J" -c "$J" \
  --data-urlencode "_csrf=$VF_CSRF" \
  "$P/owner/workspace/$T/verifactu/authorize")
VF_START_CODE=$(echo "$VF_START_RESP" | head -n 1 | awk '{print $2}')
VF_START_LOC=$(echo "$VF_START_RESP" | loc)
record "${VF_START_CODE:-000}" 302 "POST $P/owner/workspace/$T/verifactu/authorize (redirect to mock signing URL)"

VF_REQ_ID=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select digital_sign_request_id from public.verifactu_authorizations where nif='$VF_NIF' order by attempt desc limit 1" 2>/dev/null | tr -d '\r')
if [ -n "$VF_REQ_ID" ]; then
  record_match 1 "VERI*FACTU signing request created against local mock ($VF_REQ_ID)"
  VF_COMPLETE_RESP=$(curl -s -w '\n%{http_code}' -X POST -H 'Content-Type: application/json' -d '{}' "$DS_MOCK/_mock/complete/$VF_REQ_ID")
  VF_COMPLETE_CODE=$(echo "$VF_COMPLETE_RESP" | tail -n 1)
  VF_COMPLETE_BODY=$(echo "$VF_COMPLETE_RESP" | head -n -1)
  record "${VF_COMPLETE_CODE:-000}" 200 "POST $DS_MOCK/_mock/complete/$VF_REQ_ID (mock fires HMAC webhook)"
  if echo "$VF_COMPLETE_BODY" | grep -q '"webhookStatus":200'; then
    record_match 1 "Digital Sign mock webhook delivered with 200 OK"
  else
    record_match 0 "Digital Sign mock webhook delivered with 200 OK (got: $VF_COMPLETE_BODY)"
  fi
else
  record_match 0 "VERI*FACTU signing request created against local mock (request id was empty)"
fi

VF_VALID_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.verifactu_authorizations where nif='$VF_NIF' and status='VALID' and signed_pdf_path is not null and evidence_pdf_path is not null" 2>/dev/null | tr -d '\r')
if [ "$VF_VALID_ROWS" = "1" ]; then
  record_match 1 "VERI*FACTU authorisation for $VF_NIF is VALID with both PDFs stored privately"
else
  record_match 0 "VERI*FACTU authorisation for $VF_NIF is VALID with both PDFs stored privately (got: ${VF_VALID_ROWS:-0})"
fi

# Complete the remaining opening steps (service without takeaway + preview) so the location opens and starts its trial
OPEN_SVC_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" \
  --data-urlencode "_csrf=$VF_CSRF" \
  -d "dineIn=true&takeaway=false&yellow=5&red=10" \
  "$P/owner/workspace/$T/service")
record "${OPEN_SVC_CODE:-000}" 302 "POST $P/owner/workspace/$T/service (complete service opening step)"

OPEN_PREV_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J" \
  --data-urlencode "_csrf=$VF_CSRF" \
  -d "action=preview" \
  "$P/owner/workspace/$T/setup")
record "${OPEN_PREV_CODE:-000}" 302 "POST $P/owner/workspace/$T/setup (complete preview opening step)"

curl -s -o /dev/null -b "$J" -c "$J" "$P/owner/console?location=$T"
PROD_OPENED_DB=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select opened from public.owner_onboarding where tenant_id='$T'" 2>/dev/null | tr -d '\r')
PROD_TRIAL_DB=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.tenant_billing where tenant_id='$T' and trial_started_at is not null" 2>/dev/null | tr -d '\r')
if [ "$PROD_OPENED_DB" = "t" ] && [ "$PROD_TRIAL_DB" = "1" ]; then
  record_match 1 "Production location $T is open and its 30-day trial started"
else
  record_match 0 "Production location $T is open and its 30-day trial started (opened=${PROD_OPENED_DB:-empty}, trial=${PROD_TRIAL_DB:-0})"
fi

# Verify Mailpit received the OPENED email for this owner
VF_OPEN_MAIL=$("$PY" - "$LEGACY_EMAIL" "$T" <<'PYCODE'
import json, sys, time, urllib.parse, urllib.request
email, tenant = sys.argv[1], sys.argv[2]
for _ in range(10):
    try:
        q = urllib.parse.quote('to:' + email)
        search = json.load(urllib.request.urlopen('http://localhost:' + __import__('os').environ.get('FASTBITE_MAIL_UI_PORT', '8027') + '/api/v1/search?query=' + q, timeout=3))
        for item in search.get('messages', []):
            subj = item.get('Subject', '') or ''
            if tenant in subj and ('open' in subj.lower() or 'abierto' in subj.lower() or 'aberto' in subj.lower()):
                print('OK'); sys.exit(0)
    except Exception:
        pass
    time.sleep(1)
sys.exit(1)
PYCODE
)
if [ "$VF_OPEN_MAIL" = "OK" ]; then
  record_match 1 "Owner received VERI*FACTU opened email in Mailpit"
else
  record_match 0 "Owner received VERI*FACTU opened email in Mailpit"
fi

PROD_COUNTER_OPEN=$(curl -s -H 'Accept-Language: es' -b "$J" -c "$J" "$P/$T/counter")
PROD_GUEST_OPEN=$(curl -s -H 'Accept-Language: es' -b "$G" -c "$G" "$P/$T/menu")
if ! grep -qF -- 'fb-verifactu-banner' <<<"$PROD_COUNTER_OPEN" && ! grep -qF -- 'fb-verifactu-banner' <<<"$PROD_GUEST_OPEN"; then
  record_match 1 "VERI*FACTU hold banners clear after authorisation becomes VALID"
else
  record_match 0 "VERI*FACTU hold banners clear after authorisation becomes VALID"
fi

# Production location reset preserves fiscal tickets and VERI*FACTU records across sales
PROD_CT=$(curl -s -b "$J" -c "$J" "$P/$T/counter" | meta)
PROD_SALE1_RESP=$(curl -s -w '\n%{http_code}' -b "$J" -c "$J" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $PROD_CT" \
  -H "Referer: $P/$T/counter" \
  -d "{\"items\":[{\"id\":\"p1\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"customizations\":[]}],\"paid\":true,\"paymentMethod\":\"CASH\",\"cashReceived\":50}" \
  "$P/counter/api/order")
PROD_SALE1_CODE=$(echo "$PROD_SALE1_RESP" | tail -n 1)
PROD_SALE1_JSON=$(echo "$PROD_SALE1_RESP" | head -n -1)
record "$PROD_SALE1_CODE" 200 "POST $P/counter/api/order (production cash sale 1)"

PROD_SALE1_TICKET=$(echo "$PROD_SALE1_JSON" | grep -o '"ticketId":"[^"]*"' | head -1 | sed 's/"ticketId":"//; s/"$//')
PROD_SALE1_NUM=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select ticket_number from tenant_$T.fiscal_tickets where id='$PROD_SALE1_TICKET'" 2>/dev/null | tr -d '\r')
PROD_TICKETS_BEFORE=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from tenant_$T.fiscal_tickets" 2>/dev/null | tr -d '\r')

PROD_MAINT_CSRF=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=advanced&location=$T" | meta)
CLEAN_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST -b "$J" -c "$J" \
  -H "X-CSRF-TOKEN: $PROD_MAINT_CSRF" \
  -H "Referer: $P/owner/console?view=location-settings&section=advanced&location=$T" \
  "$P/$T/api/backoffice/maintenance/clean")
record "$CLEAN_CODE" 200 "POST $P/$T/api/backoffice/maintenance/clean (production location reset)"

PROD_TICKETS_AFTER=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from tenant_$T.fiscal_tickets" 2>/dev/null | tr -d '\r')
PROD_VF_COUNT=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from tenant_$T.verifactu_records where ticket_id='$PROD_SALE1_TICKET'" 2>/dev/null | tr -d '\r')
if [ "$PROD_TICKETS_AFTER" = "$PROD_TICKETS_BEFORE" ] && [ "$PROD_VF_COUNT" -ge 1 ]; then
  record_match 1 "Reset preserved fiscal tickets ($PROD_TICKETS_AFTER) and VERI*FACTU record for $PROD_SALE1_TICKET"
else
  record_match 0 "Reset preserved fiscal tickets ($PROD_TICKETS_BEFORE -> $PROD_TICKETS_AFTER, vf=$PROD_VF_COUNT)"
fi

# Re-import bundle so counter catalog has products for second sale
PROD_BUNDLE_CSRF=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=backup&location=$T" | meta)
curl -s -o /dev/null -b "$J" -c "$J" \
  -H "X-CSRF-TOKEN: $PROD_BUNDLE_CSRF" \
  -F "file=@$BUNDLE;type=application/zip" \
  "$P/$T/api/backoffice/maintenance/import-production-bundle"

PROD_CT2=$(curl -s -b "$J" -c "$J" "$P/$T/counter" | meta)
PROD_SALE2_RESP=$(curl -s -w '\n%{http_code}' -b "$J" -c "$J" \
  -H "Content-Type: application/json" \
  -H "X-CSRF-TOKEN: $PROD_CT2" \
  -H "Referer: $P/$T/counter" \
  -d "{\"items\":[{\"id\":\"p2\",\"itemId\":\"$PRODUCT\",\"quantity\":1,\"customizations\":[]}],\"paid\":true,\"paymentMethod\":\"CASH\",\"cashReceived\":50}" \
  "$P/counter/api/order")
PROD_SALE2_CODE=$(echo "$PROD_SALE2_RESP" | tail -n 1)
PROD_SALE2_JSON=$(echo "$PROD_SALE2_RESP" | head -n -1)
record "$PROD_SALE2_CODE" 200 "POST $P/counter/api/order (production cash sale 2 after reset)"

PROD_SALE2_TICKET=$(echo "$PROD_SALE2_JSON" | grep -o '"ticketId":"[^"]*"' | head -1 | sed 's/"ticketId":"//; s/"$//')
PROD_SALE2_NUM=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select ticket_number from tenant_$T.fiscal_tickets where id='$PROD_SALE2_TICKET'" 2>/dev/null | tr -d '\r')

EXPECTED_NUM=$((PROD_SALE1_NUM + 1))
if [ "$PROD_SALE2_NUM" = "$EXPECTED_NUM" ]; then
  record_match 1 "Second sale after reset got sequential ticket number ($PROD_SALE2_NUM = $EXPECTED_NUM in series RC)"
else
  record_match 0 "Second sale after reset got sequential ticket number (expected $EXPECTED_NUM, got ${PROD_SALE2_NUM:-none})"
fi

echo "== [5.5/6] Free plan pause, one-click unsubscribe & restaurant privacy PDFs"
# 1. Free plan: signup with plan=FREE (and marketing=true for the unsubscribe check below);
#    a guest order on its menu gets 402 (no Stripe Connect), and its location settings show takeaway locked.
TF="free$RANDOM"
JF="free_owner.cookies"
GF="free_guest.cookies"
FREE_SIGNUP_HTML=$(curl -s -c "$JF" -b "$JF" "$P/signup")
FREE_CSRF=$(echo "$FREE_SIGNUP_HTML" | csrf)
FREE_SIGNUP_CODE=$(curl -s -o /dev/null -w '%{http_code}' -c "$JF" -b "$JF" "$P/signup"   --data-urlencode "_csrf=$FREE_CSRF"   --data-urlencode "tenantId=$TF"   --data-urlencode "username=${TF}owner"   --data-urlencode "password=$PASS"   --data-urlencode "fullName=Free Plan Owner"   --data-urlencode "email=${TF}@example.test"   --data-urlencode "plan=FREE"   --data-urlencode "acceptTerms=true"   --data-urlencode "marketing=true")
record "$FREE_SIGNUP_CODE" 302 "POST $P/signup (plan=FREE, marketing=true)"
FREE_VERIFY=$(verification_token "${TF}@example.test" || true)
FREE_VERIFY_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/verify-email?token=$FREE_VERIFY")
record "$FREE_VERIFY_CODE" 302 "verify Free plan signup"

FREE_MENU_CSRF=$(curl -s -b "$GF" -c "$GF" "$P/$TF/menu" | meta)
FREE_ORDER_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$GF" -c "$GF"   -H "Content-Type: application/json"   -H "X-CSRF-TOKEN: $FREE_MENU_CSRF"   -H "Referer: $P/$TF/menu"   -d '{"items":[{"id":"f1","itemId":"1","quantity":1,"price":5.00}],"customerName":"Free Guest"}'   "$P/$TF/api/create-order")
record "$FREE_ORDER_CODE" 403 "POST $P/$TF/api/create-order (unauthorised Free plan location gets 403 before 402)"

FREE_LOGIN_HTML=$(curl -s -c "$JF" -b "$JF" "$P/login")
FREE_LOGIN_CSRF=$(echo "$FREE_LOGIN_HTML" | csrf)
FREE_LOGIN_RESP=$(curl -s -i -c "$JF" -b "$JF" "$P/login"   --data-urlencode "_csrf=$FREE_LOGIN_CSRF"   --data-urlencode "username=${TF}owner"   --data-urlencode "password=$PASS")
FREE_LOGIN_CODE=$(echo "$FREE_LOGIN_RESP" | head -n 1 | awk '{print $2}')
FREE_LOGIN_LOC=$(echo "$FREE_LOGIN_RESP" | loc)
record_redirect "$FREE_LOGIN_CODE" "$FREE_LOGIN_LOC" "$P" "/owner/console" "POST $P/login (Free plan owner)"

FREE_SETTINGS_OUT="free_settings.html"
FREE_SETTINGS_CODE=$(curl -s -o "$FREE_SETTINGS_OUT" -w '%{http_code}' -b "$JF" -c "$JF"   "$P/owner/console?view=location-settings&section=general&location=$TF")
record "$FREE_SETTINGS_CODE" 200 "GET $P/owner/console?view=location-settings&section=general&location=$TF"
if grep -q "Locked on the Free Plan" "$FREE_SETTINGS_OUT" 2>/dev/null; then
  record_match 1 "Free plan location settings show takeaway locked"
else
  record_match 0 "Free plan location settings show takeaway locked"
fi

# 2. Unsubscribe: issue token for ${TF}owner, GET (200, nothing withdrawn), POST (200, withdrawn_at set), tampered token (400)
UNSUB_RESP=$(curl -s -w '
%{http_code}' -H "X-FastBite-Jobs-Secret: $JOBS_SECRET"   "$P/internal/jobs/unsubscribe-token?username=${TF}owner" || true)
UNSUB_ISSUE_CODE=$(echo "$UNSUB_RESP" | tail -n 1)
UNSUB_TOKEN=$(echo "$UNSUB_RESP" | head -n -1 | tr -d '
')
record "${UNSUB_ISSUE_CODE:-000}" 200 "GET $P/internal/jobs/unsubscribe-token (authenticated with secret)"

UNSUB_GET_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/legal/unsubscribe?token=$UNSUB_TOKEN" || true)
record "${UNSUB_GET_CODE:-000}" 200 "GET $P/legal/unsubscribe?token=... (confirmation page)"

MKT_ACTIVE_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.legal_acceptances where username='${TF}owner' and document='marketing' and withdrawn_at is null" 2>/dev/null | tr -d '
')
[[ "$MKT_ACTIVE_ROWS" == "1" ]] && MKT_STILL_ACTIVE=1 || MKT_STILL_ACTIVE=0
record_match "$MKT_STILL_ACTIVE" "GET unsubscribe link does not withdraw consent"

UNSUB_POST_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST   --data-urlencode "token=$UNSUB_TOKEN"   "$P/legal/unsubscribe" || true)
record "${UNSUB_POST_CODE:-000}" 200 "POST $P/legal/unsubscribe (withdraw consent)"

MKT_WITHDRAWN_ROWS=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from public.legal_acceptances where username='${TF}owner' and document='marketing' and withdrawn_at is not null" 2>/dev/null | tr -d '
')
[[ "$MKT_WITHDRAWN_ROWS" == "1" ]] && MKT_WITHDRAWN=1 || MKT_WITHDRAWN=0
record_match "$MKT_WITHDRAWN" "POST unsubscribe link sets withdrawn_at in fastbite_production"

BAD_UNSUB_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/legal/unsubscribe?token=${UNSUB_TOKEN}tampered" || true)
record "${BAD_UNSUB_CODE:-000}" 400 "GET $P/legal/unsubscribe (tampered token gets 400)"

# 3. Privacy PDF: upload valid PDF as release owner ($J), check /$T/privacy and /$T/privacy/pdf, refuse non-PDF, restore generated
PDF_FILE="valid_privacy.pdf"
PDF_DOWN="downloaded_privacy.pdf"
BAD_PDF_FILE="not_a_pdf.txt"
printf '%%PDF-1.4
1 0 obj << /Type /Catalog >> endobj
trailer << /Root 1 0 R >>
%%%%EOF
' > "$PDF_FILE"
printf 'plain text not a pdf
' > "$BAD_PDF_FILE"

PDF_CSRF=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=legal&location=$T" | meta)
PDF_UPLOAD_CODE=$(curl -s -o /dev/null -w '%{http_code}' -b "$J" -c "$J"   -H "X-CSRF-TOKEN: $PDF_CSRF"   -F "file=@$PDF_FILE;type=application/pdf"   "$P/owner/workspace/$T/privacy-notice")
record "${PDF_UPLOAD_CODE:-000}" 302 "POST $P/owner/workspace/$T/privacy-notice (valid PDF upload)"

PRIVACY_PAGE_OUT="privacy_pdf_page.html"
PRIVACY_PAGE_CODE=$(curl -s -o "$PRIVACY_PAGE_OUT" -w '%{http_code}' "$P/$T/privacy" || true)
record "${PRIVACY_PAGE_CODE:-000}" 200 "GET $P/$T/privacy (with active PDF)"
if grep -q "/$T/privacy/pdf" "$PRIVACY_PAGE_OUT" 2>/dev/null && grep -q "privacy-pdf-frame" "$PRIVACY_PAGE_OUT" 2>/dev/null; then
  record_match 1 "GET $P/$T/privacy shows the restaurant PDF page"
else
  record_match 0 "GET $P/$T/privacy shows the restaurant PDF page"
fi

PRIVACY_PDF_HEADERS="privacy_pdf_headers.txt"
PRIVACY_PDF_CODE=$(curl -s -D "$PRIVACY_PDF_HEADERS" -o "$PDF_DOWN" -w '%{http_code}' "$P/$T/privacy/pdf" || true)
record "${PRIVACY_PDF_CODE:-000}" 200 "GET $P/$T/privacy/pdf (serves active PDF)"
if grep -qi '^content-type: application/pdf' "$PRIVACY_PDF_HEADERS" 2>/dev/null && cmp -s "$PDF_FILE" "$PDF_DOWN"; then
  record_match 1 "GET $P/$T/privacy/pdf returns application/pdf with the uploaded bytes"
else
  record_match 0 "GET $P/$T/privacy/pdf returns application/pdf with the uploaded bytes"
fi

BAD_PDF_CSRF=$(curl -s -b "$J" -c "$J" "$P/owner/console?view=location-settings&section=legal&location=$T" | meta)
BAD_PDF_RESP=$(curl -s -D - -o /dev/null -b "$J" -c "$J"   -H "X-CSRF-TOKEN: $BAD_PDF_CSRF"   -F "file=@$BAD_PDF_FILE;type=text/plain"   "$P/owner/workspace/$T/privacy-notice")
BAD_PDF_CODE=$(echo "$BAD_PDF_RESP" | head -n 1 | awk '{print $2}')
BAD_PDF_LOC=$(echo "$BAD_PDF_RESP" | loc)
record "${BAD_PDF_CODE:-000}" 302 "POST $P/owner/workspace/$T/privacy-notice (non-PDF upload redirect)"
if [[ "$BAD_PDF_LOC" =~ ^/ ]]; then
  BAD_PDF_LOC="$P$BAD_PDF_LOC"
fi
BAD_PDF_PAGE=$(curl -s -b "$J" -c "$J" "$BAD_PDF_LOC")
PDF_COUNT_DB=$($DC exec -T postgres psql -U fastbite -d fastbite_production -tAc "select count(*) from tenant_$T.guest_privacy_notices" 2>/dev/null | tr -d '
')
if echo "$BAD_PDF_PAGE" | grep -q "The selected file is not a PDF." && [ "$PDF_COUNT_DB" = "1" ]; then
  record_match 1 "Non-PDF upload is refused and keeps active PDF unchanged"
else
  record_match 0 "Non-PDF upload is refused and keeps active PDF unchanged (count=$PDF_COUNT_DB)"
fi

GEN_CSRF=$(echo "$BAD_PDF_PAGE" | meta)
USE_GEN_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST -b "$J" -c "$J"   -H "X-CSRF-TOKEN: $GEN_CSRF"   "$P/owner/workspace/$T/privacy-notice/generated")
record "${USE_GEN_CODE:-000}" 302 "POST $P/owner/workspace/$T/privacy-notice/generated (use generated notice)"

GEN_PAGE=$(curl -s "$P/$T/privacy" || true)
GEN_PDF_CODE=$(curl -s -o /dev/null -w '%{http_code}' "$P/$T/privacy/pdf" || true)
if ! echo "$GEN_PAGE" | grep -q "privacy-pdf-frame" && [ "$GEN_PDF_CODE" = "404" ]; then
  record_match 1 "GET $P/$T/privacy restores the generated privacy notice"
else
  record_match 0 "GET $P/$T/privacy restores the generated privacy notice (pdf_code=$GEN_PDF_CODE)"
fi

echo "== [6/6] Static assets, Self-hosted fonts & Scheduled jobs endpoint"
for asset in "/js/live-updates.js" "/css/fonts.css" "/css/fonts/dm-sans-latin.woff2" "/css/fonts/manrope-latin.woff2" "/js/qrcode.min.js"; do
  check "$G" "$S$asset"
  check "$G" "$P$asset"
done

for base in "$P" "$S"; do
  UNAUTH_JOBS_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$base/internal/jobs/run" || true)
  record "${UNAUTH_JOBS_CODE:-000}" 401 "POST $base/internal/jobs/run (unauthorized without secret)"

  AUTH_JOBS_CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST \
    -H "X-FastBite-Jobs-Secret: $JOBS_SECRET" \
    "$base/internal/jobs/run" || true)
  record "${AUTH_JOBS_CODE:-000}" 200 "POST $base/internal/jobs/run (authenticated with secret)"
done

# A Spanish browser gets Spanish: the native image must contain every language of the messages
SPANISH_MENU=$(curl -s -H 'Accept-Language: es' "$P/$T/menu" || true)
if [[ "$SPANISH_MENU" == *'class="menu-title">Carta</h1>'* ]]; then
  record_match 1 "$P/$T/menu answers in Spanish to a Spanish browser"
else
  record_match 0 "$P/$T/menu answers in Spanish to a Spanish browser"
fi

SPANISH_HOME=$(curl -s -H 'Accept-Language: es' "$P/" || true)
if [[ "$SPANISH_HOME" == *"preparado para VERI*FACTU"* ]]; then
  record_match 1 "$P/ answers in Spanish to a Spanish browser"
else
  record_match 0 "$P/ answers in Spanish to a Spanish browser"
fi

# A restaurant that doesn't exist gets the branded 404, never Spring's Whitelabel page or a 500
for url in "$P/nosuchplace$T/menu" "$S/nosuchplace$T/counter" "$P/$T/menu/no-such-page"; do
  # As a browser asks: API callers (no text/html) get the JSON error instead
  NOT_FOUND_OUT=$(curl -s -H 'Accept: text/html' -w '\n%{http_code}' "$url" || true)
  NOT_FOUND_CODE=$(echo "$NOT_FOUND_OUT" | tail -n 1)
  record "$NOT_FOUND_CODE" 404 "GET $url"
  if [[ "$NOT_FOUND_OUT" == *confirmation-card* && "$NOT_FOUND_OUT" != *[Ww]hitelabel* ]]; then
    record_match 1 "$url shows the FastBite error page"
  else
    record_match 0 "$url shows the FastBite error page"
  fi
done

# The public schema holds only platform tables (V23); restaurant data lives in tenant_* schemas.
PLATFORM_TABLES="account_email_limits account_email_outbox account_tokens admin_audit_log admin_exceptions brasatech_invoice_credit_notes brasatech_invoice_series brasatech_invoices brasatech_pending_corrections brasatech_verifactu_chain brasatech_verifactu_installations brasatech_verifactu_records digital_sign_webhook_events fiscal_issuers flyway_schema_history group_quote_requests guest_action_limits guest_action_lock job_last_runs legal_acceptances location_appearance location_name_holds location_promotion_lease location_promotions nif_trials owner_appearance owner_onboarding owner_setup_tokens pending_owner_deletions pending_registrations pending_sandbox_deletions pending_sandbox_exception_syncs pending_sandbox_owner_deletions pending_sandbox_session_invalidations sandbox_owner_deletion_watermarks sandbox_provisioning sandbox_pruning_settings sandbox_pruning_settings_audit sandbox_pruning_state sandbox_sign_in signup_reservation_lock spring_session spring_session_attributes stripe_unmatched_invoices stripe_webhook_events subscription_plan_features subscription_plan_prices subscription_plans tenant_billing tenant_lifecycle tenant_locations user_roles users verifactu_authorizations"
for db in fastbite_production fastbite_sandbox; do
  PUBLIC_TABLES=$($DC exec -T postgres psql -U fastbite -d "$db" -tAc "select string_agg(table_name, ' ' order by table_name) from information_schema.tables where table_schema = 'public'" 2>/dev/null | tr -d '\r')
  if [ "$PUBLIC_TABLES" = "$PLATFORM_TABLES" ]; then
    record_match 1 "$db: public holds only the platform tables"
  else
    record_match 0 "$db: public holds only the platform tables (got: ${PUBLIC_TABLES:-none})"
  fi
done

echo "== Checking logs for errors since run start ($SINCE)"
ERROR_PATTERN="TemplateProcessingException|SpelEvaluationException|MissingReflectionRegistrationError| ERROR "
PROD_ERRORS=$($DC logs --since "$SINCE" production 2>&1 | grep -E "$ERROR_PATTERN" || true)
SANDBOX_ERRORS=$($DC logs --since "$SINCE" sandbox 2>&1 | grep -E "$ERROR_PATTERN" || true)

ERR_COUNT=0
if [ -n "$PROD_ERRORS" ]; then
  echo "Production errors detected:"
  echo "$PROD_ERRORS"
  ERR_COUNT=$((ERR_COUNT + $(echo "$PROD_ERRORS" | wc -l)))
fi

if [ -n "$SANDBOX_ERRORS" ]; then
  echo "Sandbox errors detected:"
  echo "$SANDBOX_ERRORS"
  ERR_COUNT=$((ERR_COUNT + $(echo "$SANDBOX_ERRORS" | wc -l)))
fi

echo "========================================================"
echo "SUMMARY: Checked $TOTAL items, $FAILED failures, $ERR_COUNT errors logged."
echo "========================================================"

if [ "$FAILED" -ne 0 ] || [ "$ERR_COUNT" -ne 0 ]; then
  exit 1
fi

exit 0
