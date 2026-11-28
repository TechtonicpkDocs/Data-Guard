# Data Guard Pro — TECHTONICPK

Business app: kisi bhi Android phone ka mobile-data quota (misal 40 GB) pura
hote hi us phone ka **pora internet band** kar deta hai, aur **hotspot on
karte hi bhi internet band** ho jata hai — taake koi apna data share na kar sake.

## Kaise kaam karta hai
- Kill-switch VPN: quota pura hote hi app ek local VPN khol deti hai jo koi
  packet forward nahi karti — internet band. VPN band hote hi internet wapas.
- Hotspot detect: hotspot on hote hi usi waqt internet kaat diya jata hai.
  (Sach: koi normal app hotspot ka button seedha band nahi kar sakti —
  ye uska asar khatam karne ka tareeqa hai.)
- Usage counting: NetworkStatsManager (Usage access) — TrafficStats fallback.
- Guard PIN (default 1234) — guard band karna aur setting badalna PIN se mehfooz.
- License: TPK1, 7 din trial, phir license key (product: data-guard-pro).
- Price (TECHTONICPK standard): Rs. 15,000 one-time + Rs. 500/month.

## Build
GitHub Actions (build-debug.yml) — har push par debug APK banta hai.
Native build sirf GitHub se (minSdk 24, targetSdk 34, AGP 8.5.2, Kotlin 1.9.24).

## Sach (imandari se)
- App uninstall karne ya band karne se block khatam ho jata hai.
- Battery optimization off rakhna zaroori hai warna Android service maar deta hai.
