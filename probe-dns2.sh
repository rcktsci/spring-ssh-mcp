#!/bin/bash
cd /root
run() { NDMS_IDLE=8 NDMS_CMD_TIMEOUT=90 timeout 120 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. DHCP на Home (что получает ноутбук) ==='
run 'show ip dhcp Home' | grep -aE '###|dns|server|option|gateway|domain' | head -20

echo '=== 2. DNS-резолв с роутера: заблокированные домены ==='
run 'tools ping youtube.com count 2' | grep -aE 'PING|bytes from|packets transmitted|###' | head -8
run 'tools ping google.com count 2' | grep -aE 'PING|bytes from|packets transmitted|###' | head -8
run 'tools ping vk.ru count 2' | grep -aE 'PING|bytes from|packets transmitted|###' | head -8

echo '=== 3. Достижимость резолверов (с точки зрения роутера, Китай) ==='
run 'tools ping 1.1.1.1 count 2' | grep -aE 'PING|bytes from|packets transmitted|###' | head -6
run 'tools ping 77.88.8.8 count 2' | grep -aE 'PING|bytes from|packets transmitted|###' | head -6
run 'tools ping 9.9.9.10 count 2' | grep -aE 'PING|bytes from|packets transmitted|###' | head -6

echo '=== 4. Что показывает сам dns-proxy ==='
run 'show dns-proxy' | head -30
