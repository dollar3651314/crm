# deploy/crm.test.mjs 的反例（crm-sim-restore-topup-review#1 🟡3）：机器检查"不把从库里读出来的整段数据当参数传给 python3 -c"要报 a、b、f、g、h，不报 c、d、e（c 经别的变量转一手，认不出，写在检查的注释里）。不会被执行
crm_mysql() { docker exec mysql; }
rd() {
  printf 'SELECT 1;' | crm_mysql -N -B -r
}
rd2() { local x; x="$(rd)"; printf '%s' "$x"; }
a() {
  local rows
  rows="$(printf '%s\n' 'SELECT a FROM t;' | crm_mysql -N -B -r)" || return 4
  python3 -c '
import sys
print(sys.argv[1])' "$rows" || return 3
}
b() {
  local r
  r="$(rd2)"
  out="$(python3 -c 'import sys; print(1)' "$r" "$floor")"
}
c() {
  local rows m
  rows="$(rd)"
  m="$(other <<< "$rows")"
  python3 -c 'print(1)' x "${m}"
}
d() {
  local rows
  rows="$(rd)"
  python3 -c 'import sys; print(sys.stdin.read())' <<< "$rows"
  printf '%s' "$rows" | python3 -c 'import sys' "$1"
}
e() {
  local n
  n="$(rd)"
  [[ "$n" =~ ^[0-9]{1,19}$ ]] || n=0
  python3 -c 'print(1)' "$n"
}
f() {
  local rows
  rows="$(cat)"
  python3 -c 'it'\''s' "$rows"
}
g() {
  local rows
  rows=$(rd)
  python3 -c 'print(1)' "$rows"
}
h() {
  local n
  n="$(rd)"
  [[ "$n" =~ ^.*$ ]] || n=0
  python3 -c 'print(1)' "$n"
}
