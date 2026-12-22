#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. debug ? ==='
run 'dns-proxy debug ?' | grep -avE '^(NDMS|This software|using it|check http)' | head -10

echo '=== 2. route rule ? (внутри контекста dns-proxy, одной командой) ==='
run 'dns-proxy route rule ?' | grep -avE '^(NDMS|This software|using it|check http)' | head -18

echo '=== 3. Состояние dns-proxy: debug/proxy-config ==='
run 'show dns-proxy' | grep -aE 'proxy-name|proxy-config|debug|timeout|proceed|srr' | head -12

echo '=== 4. Блок dns-proxy в running-config (debug есть?) ==='
run 'show running-config' 2>/dev/null | sed -n '/^dns-proxy$/,/^!$/p'
