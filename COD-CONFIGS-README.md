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

## دکمهٔ اتصال

هر کارت یک دکمهٔ «اتصال» و «قطع» دارد و فقط برای کالاف دیوتی کار می‌کند (اگر نصب نباشد، پیام خطا می‌دهد).

- ورودی فقط DNS: ابتدا DNSها تست می‌شوند و سپس یک تونل DNS فقط برای کالاف دیوتی ساخته می‌شود؛ ترافیک بازی از مسیر عادی می‌رود.
- ورودی با `config` کامل WireGuard (`[Peer]` و `Endpoint`): تونل واقعی WireGuard فقط برای کالاف دیوتی راه می‌افتد.
- فقط DNS از نوع IPv4 پشتیبانی می‌شود.
- کپی داخل اپ: `app/src/main/assets/cod-configs.json` (وقتی GitHub در دسترس نباشد). فایل ریشه را هم هماهنگ نگه دارید.
