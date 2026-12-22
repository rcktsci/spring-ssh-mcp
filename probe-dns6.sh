#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. Включаю debug ==='
run 'dns-proxy debug' | grep -aE '###|Debug|debug|error' | head -6

echo '=== 2. Резолв: домен ВНЕ списков (example.com) ==='
run 'tools ping example.com count 1' | grep -aE 'PING|bytes from|packets transmitted' | head -4

echo '=== 3. Резолв: домен из list-4 -> Wireguard0 (vk.ru) ==='
run 'tools ping vk.ru count 1' | grep -aE 'PING|bytes from|packets transmitted' | head -4

echo '=== 4. Резолв: домен из list-1 -> Wireguard1 (youtube.com) ==='
run 'tools ping youtube.com count 1' | grep -aE 'PING|bytes from|packets transmitted' | head -4

echo '=== 5. Читаю лог: кто спрашивал и через какой upstream ==='
run 'show log' 2>/dev/null | grep -aiE 'dns|upstream|405[0-9][0-9]|192\.168\.2\.' | tail -45
run 'log' 2>/dev/null | grep -aiE 'dns|upstream|405[0-9][0-9]' | tail -25

echo '=== 6. Выключаю debug ==='
run 'no dns-proxy debug' | grep -aE '###|error|Error' | head -4
