#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=90 timeout 130 python3 /root/ndms.py "$@" 2>&1; }

echo '=== A. Что можно в контексте dns-proxy ==='
run 'dns-proxy ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -30

echo '=== B. Подкоманда tls ==='
run 'dns-proxy' 'tls ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -20

echo '=== C. Подкоманда route ==='
run 'route ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -20

echo '=== D. ip name-server ==='
run 'ip name-server ?' | grep -avE '^(NDMS|This software|using it|check http|$)' | head -20
