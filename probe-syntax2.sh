#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=90 timeout 130 python3 /root/ndms.py "$@" 2>&1; }

echo '=== A. route внутри dns-proxy ==='
run 'dns-proxy' 'route ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -22

echo '=== B. tls upstream форма ==='
run 'dns-proxy' 'tls upstream ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -22

echo '=== C. https upstream форма ==='
run 'dns-proxy' 'https upstream ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -22

echo '=== D. есть ли no-формы для удаления ==='
run 'dns-proxy' 'no ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -22
