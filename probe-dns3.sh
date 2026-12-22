#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=70 timeout 100 python3 /root/ndms.py "$@" 2>&1; }

echo '=== A. Пинг по домену, полный вывод (нет в списках) ==='
run 'tools ping example.com count 2' | head -12
echo '=== B. Пинг по домену из списка list-4 (vk.ru -> Wireguard0) ==='
run 'tools ping vk.ru count 2' | head -12
echo '=== C. Пинг по домену из списка list-1 (youtube -> Wireguard1) ==='
run 'tools ping youtube.com count 2' | head -12
echo '=== D. Сегмент Home: DHCP-опции (dns) ==='
grep -nE 'interface Bridge|interface Home|dhcp |option 6|option 15|name-server|ip pool' /root/dns_cfg.txt | sed -n '1,40p'
echo '=== E. Что именно видно в б��оке dns-proxy построчно ==='
sed -n '/^dns-proxy$/,/^!$/p' /root/dns_cfg.txt
