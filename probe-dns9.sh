#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. Роутер жив? ==='
run 'show version' | grep -aE 'release|title|model|###' | head -5

echo '=== 2. Состояние dns-proxy (не тронул, только смотрю) ==='
run 'show dns-proxy' | grep -aE 'proxy-name|dns_server|timeout|proceed|proxy-status|stat_' | head -20

echo '=== 3. Туннели на роутере (только чтение) ==='
run 'show interface Wireguard0' | grep -aE 'description:|last-handshake|online:' | head -6

echo '=== 4. Связность по IP (без DNS) ==='
run 'tools ping 1.1.1.1 count 1' | grep -aE 'PING|bytes from|packets transmitted' | head -4

echo '=== 5. Резолв домена из списка ==='
run 'tools ping vk.ru count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4
