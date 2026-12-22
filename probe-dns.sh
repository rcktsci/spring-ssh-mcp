#!/bin/bash
cd /root
NDMS_IDLE=12 NDMS_CMD_TIMEOUT=200 timeout 280 python3 /root/ndms.py 'show running-config' > /root/dns_cfg.txt 2>&1
echo "LINES=$(wc -l < /root/dns_cfg.txt)"
echo '=== DNS-PROXY БЛОК ==='
sed -n '/^service dns-proxy/,/^!/p' /root/dns_cfg.txt
echo '=== NAME-SERVERS / DNS ==='
grep -nE 'ip name-server|ip dhcp option|name-server|dns-proxy|forward' /root/dns_cfg.txt | head -30
echo '=== СПИСКИ ДОМЕНОВ (include) ==='
grep -nE 'object-group fqdn|include ' /root/dns_cfg.txt | head -70
