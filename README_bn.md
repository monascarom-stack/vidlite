# VidLite — APK বানানোর নিয়ম

## পদ্ধতি ১: কম্পিউটার ছাড়া (GitHub Actions)
1. github.com-এ অ্যাকাউন্ট খুলুন, নতুন repository বানান।
2. এই প্রজেক্টের সব ফাইল ও ফোল্ডার (`.github` সহ) আপলোড করুন।
3. repository-র **Actions** ট্যাবে যান → **Build APK** চলতে দিন (৫–১০ মিনিট)।
4. শেষ হলে রান খুলে নিচে **Artifacts** থেকে `VidLite-apk` নামিয়ে ZIP খুলুন → `app-debug.apk` ফোনে ইনস্টল করুন।
   (ফোনে "অজানা উৎস থেকে ইনস্টল" চালু করতে হবে)

## পদ্ধতি ২: Android Studio
প্রজেক্ট ফোল্ডারটি Android Studio-তে Open করুন → Sync → Build > Build APK(s)।

## নোট
- Android 10+ ফোনে চলবে (arm64)। ভিডিও সেভ হয় Download/VidLite ফোল্ডারে।
- সাইট বদলালে ডাউনলোড ব্যর্থ হলে yt-dlp আপডেট দরকার: `youtubedl-android` ভার্সন নম্বর বাড়ান (app/build.gradle.kts)।
