# کانفیگ DNS کالاف دیوتی در NYX-GAME

فایل `cod-configs.json` در ریشه مخزن قرار دارد. اپ آن را از شاخه `main` دریافت می‌کند:

`https://raw.githubusercontent.com/nyxpari/NYX-GAME/main/cod-configs.json`

نمونه DNS مستقیم:

```json
[
  {
    "name": "DNS فنلاند",
    "type": "wireguard-dns",
    "dns": "1.1.1.1, 8.8.8.8"
  }
]
```

یا DNS را از خط `DNS = ...` در کانفیگ WireGuard بخوانید:

```json
[
  {
    "name": "DNS استخراج‌شده از WireGuard",
    "type": "wireguard-dns",
    "config": "[Interface]\nPrivateKey = YOUR_PRIVATE_KEY\nAddress = 10.0.0.2/32\nDNS = 1.1.1.1, 8.8.8.8\n"
  }
]
```

فیلدهای `Endpoint` و `AllowedIPs` برای این حالت DNS-only لازم نیستند. اپ هر DNS را با پرس‌وجوی واقعی DNS روی UDP/53 آزمایش می‌کند و نتیجه را «وصل» یا «قطع» نشان می‌دهد. این نتیجه فقط پاسخ‌گویی DNS را تأیید می‌کند، نه برقرار بودن تونل VPN. برای تونل واقعی WireGuard، کانفیگ کامل شامل `[Interface]` و `[Peer]` و کلیدها و Endpoint معتبر لازم است.

پس از ویرایش فایل در GitHub، در اپ وارد تب «کانفیگ کالاف دیوتی» شوید و «بارگذاری مجدد» را بزنید.
