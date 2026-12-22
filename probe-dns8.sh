#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=80 timeout 110 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. Состояние трёх туннелей на роутере ==='
run 'show interface Wireguard0' | grep -aE 'description:|last-handshake|online:|link:|state:' | head -8
run 'show interface Wireguard1' | grep -aE 'description:|last-handshake|online:|link:|state:' | head -8
run 'show interface Wireguard2' | grep -aE 'description:|last-handshake|online:|link:|state:' | head -8

echo '=== 2. Связность БЕЗ DNS (по IP) ==='
run 'tools ping 1.1.1.1 count 1' | grep -aE 'PING|bytes from|packets transmitted' | head -4

echo '=== 3. Связность С DNS (домен из списка list-4 -> Wireguard0) ==='
run 'tools ping vk.ru count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4

echo '=== 4. Домен ВНЕ списков ==='
run 'tools ping example.com count 1' | grep -aE 'sending|PING|bytes from|packets transmitted' | head -4

echo '=== 5. Маршрут по умолчанию сейчас ==='
run 'show ip route' | grep -aE '^0.0.0.0|^10.8' | head -6
