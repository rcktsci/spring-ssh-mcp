#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. Что такое route rule ==='
run 'dns-proxy' 'route rule ?' | grep -avE '^(NDMS|This software|using it|check http)' | head -25

echo '=== 2. Синтаксис route с интерфейсом ==='
run 'dns-proxy' 'route object-group ?' | grep -avE '^(NDMS|This software|using it|check http)' | head -18

echo '=== 3. Состояние debug (я его включал - проверяю, что выключен) ==='
run 'show dns-proxy' | grep -aE 'debug|proxy-config|timeout|proceed|srr' | head -10
run 'show running-config' 2>/dev/null | grep -aE 'dns-proxy|debug' | head -12
