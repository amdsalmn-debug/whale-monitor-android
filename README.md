# Whale Monitor (Android)

Binance Futures'in ucretsiz public API'lerini kullanarak coklu coin uzerinde
olasiliksal AL/SAT sinyali ureten, sesli uyari veren Android uygulamasi.

whale_monitor.py (Termux scripti) ile ayni mantigin Kotlin karsiligidir.

## Nasil derlenir (GitHub Actions ile, telefonda derlemeye gerek yok)

1. GitHub'da bos bir repo olustur (ornegin `whale-monitor-android`).
2. Bu klasoru Termux'tan push et:
   ```
   cd whale-monitor-android
   git init
   git add -A
   git commit -m "ilk surum"
   git branch -M main
   git remote add origin https://github.com/amdsalmn-debug/whale-monitor-android.git
   git push -u origin main
   ```
3. GitHub'da repo sayfasinda **Actions** sekmesine git, "Build APK" workflow'unun
   bitmesini bekle (yesil tik).
4. Tamamlaninca o calismaya tikla, en alttaki **Artifacts** kisminda
   `whale-monitor-apk` isimli zip'i indir, ic;inde `app-debug.apk` var.
5. APK'yi telefonuna indirip ac, "bilinmeyen kaynaklardan kuruluma izin ver"
   derse izin ver, kur.
6. Uygulamayi ac, "Baslat" tusuna bas, bildirim izni gelirse izin ver.

## Onemli siniri

Skor, GERCEKLESMIS likidasyon + acik pozisyon orani + funding verisinden
turetilen istatistiksel bir egilimdir; kesin pozisyon/fiyat verisi degildir
(hicbir borsa bunu disari vermez). Yatirim tavsiyesi degildir.
