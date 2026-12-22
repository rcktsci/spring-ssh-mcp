#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 0. Жив ли роутер ==='
timeout 8 bash -c 'exec 3<>/dev/tcp/10.8.9.2/22' 2>/dev/null && echo ROUTER_SSH_OK || echo ROUTER_SSH_FAIL
awg show awg-hub | grep -E 'latest handshake'

echo '=== 1. example.com (вне списков) ==='
run 'tools ping example.com count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4

echo '=== 2. vk.ru (list-4 -> Wireguard0) ==='
run 'tools ping vk.ru count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4

echo '=== 3. youtube.com (list-1 -> Wireguard1) ==='
run 'tools ping youtube.com count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4

echo '=== 4. telegram.org (list-3 -> Wireguard1) ==='
run 'tools ping telegram.org count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4

echo '=== 5. Где лог: ищу команды ==='
run 'log ?' | grep -avE '^(NDMS|This software|using it|check http)' | head -12
run 'show system log' 2>/dev/null | grep -aiE 'dns|upstream' | tail -20
