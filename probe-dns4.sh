#!/bin/bash
cd /root
run() { NDMS_IDLE=12 NDMS_CMD_TIMEOUT=90 timeout 130 python3 /root/ndms.py "$@" 2>&1; }

echo '=== 1. Резолв через дефолтный (непривязанный) upstream ==='
run 'tools ping cloudflare-dns.com count 2' | grep -aE '###|sending|bytes from|packets transmitted|unknown|### ' | head -8
echo '=== 2. Резолв обычного домена ==='
run 'tools ping example.com count 2' | grep -aE '###|sending|bytes from|packets transmitted' | head -8
echo '=== 3. Резолв через привязанный (Wireguard1) ==='
run 'tools ping dns.google count 2' | grep -aE '###|sending|bytes from|packets transmitted' | head -8
echo '=== 4. Сегмент Home / Bridge0: как клиенты получают DNS ==='
sed -n '189,232p' /root/dns_cfg.txt
echo '=== 5. DHCP-пулы и выдача DNS клиентам ==='
sed -n '395,420p' /root/dns_cfg.txt
