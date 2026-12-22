#!/bin/bash
cd /root
run() { NDMS_IDLE=10 NDMS_CMD_TIMEOUT=90 timeout 130 python3 /root/ndms.py "$@" 2>&1; }

echo '=== A. Справка по параметрам выбора upstream ==='
run 'dns-proxy timeout ?' | grep -aE 'timeout|Usage|template|^\s+[a-z]' | head -12
run 'dns-proxy proceed ?' | grep -aE 'proceed|Usage|template|^\s+[a-z]' | head -12
run 'dns-proxy srr-reset ?' | grep -aE 'srr|Usage|template|^\s+[a-z]' | head -12
run 'dns-proxy debug ?' | grep -aE 'debug|Usage|template|^\s+[a-z]' | head -12

echo '=== B. Сегмент Home: клиенты заходят в dns-proxy? ==='
sed -n '189,232p' /root/dns_cfg.txt

echo '=== C. Есть ли google.com в списках? ==='
grep -nE 'include (www\.)?google' /root/dns_cfg.txt || echo '>>> google.com НЕТ ни в одном списке'
grep -nE 'include (www\.)?yandex|include gstatic|include googlevideo' /root/dns_cfg.txt

echo '=== D. Что лежит в /var/ndnproxymain.stat (счётчики upstream) ==='
run 'show dns-proxy' | grep -aE 'dns_server|timeout|proceed|srr|stat_' | head -20
