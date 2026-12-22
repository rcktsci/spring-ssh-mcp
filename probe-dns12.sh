#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. ПОЛНЫЙ show dns-proxy (без grep) ==='
run 'show dns-proxy' | head -70

echo '=== 2. Параметры: значения сейчас ==='
run 'show dns-proxy' | grep -aE 'timeout|proceed|srr|max-ttl|rebind|rpc_|stat_' | head -14
