# تطبيق الدنف — بناء ملف APK عبر GitHub

المشروع جاهز بالكامل لبناء ملف التثبيت (**APK**) تلقائياً باستخدام **GitHub Actions** دون الحاجة لتثبيت Android Studio على جهازك.

## خطوات بناء وتحميل الـ APK عبر GitHub

1. ارفع ملفات المشروع إلى مستودع على **GitHub** (على فرع `main` أو `master`).
2. افتح تبويب **Actions** في صفحة المستودع على GitHub.
3. سيبدأ سير العمل **`Build Android APK`** تلقائياً عند كل `push`، أو يمكنك تشغيله يدوياً من **`Run workflow`**.
4. بعد انتهاء البناء بنجاح (خلال دقائق)، انزل إلى قسم **Artifacts** أسفل صفحة التشغيل وحمّل:
   - **`AlDanaf-debug-apk`** ← ملف `AlDanaf-debug.apk` جاهز للتثبيت المباشر على أي هاتف أندرويد.

## بناء نسخة Release بتوقيع خاص (اختياري)

لبناء `AlDanaf-release.apk` بمفتاح توقيع دائم خاص بك:
1. أنشئ ملف مفتاح (`my-upload-key.jks`) بالـ `alias` المسمى `upload` وحوّله إلى Base64.
2. من إعدادات المستودع (**Settings → Secrets and variables → Actions**)، أضف المتغيرات التالية:
   - `KEYSTORE_BASE64`: محتوى ملف `.jks` بصيغة Base64.
   - `STORE_PASSWORD`: كلمة مرور الـ keystore.
   - `KEY_PASSWORD`: كلمة مرور المفتاح.
3. شغّل الـ workflow واختر `release` أو `both`، أو ادفع وسم إصدار مثل `v1.0.0` ليتم نشر الـ APK تلقائياً في **GitHub Releases**.

## تفعيل التسميع الأونلاين (Whisper) في APK المبني عبر GitHub

لأن ملف `.env` غير مرفوع على GitHub لحماية المفتاح، يجب إضافة مفتاح Whisper في أسرار المستودع قبل البناء:
1. افتح المستودع على GitHub ← **Settings → Secrets and variables → Actions → New repository secret**.
2. أنشئ سراً بالاسم **`WHISPER_API_KEY`** وضع في قيمته مفتاح API الخاص بك (مثل مفتاح Groq الذي يبدأ بـ `gsk_...`).
3. أعد تشغيل سير العمل **`Build Android APK`** وحمّل الـ APK الجديد.

> **تنبيه أمني:** لا تنشر ملف APK يحتوي على مفتاح API شخصي بشكل عام، لأن أي شخص يمكنه فك حزمة الـ APK واستخراج المفتاح. إذا كنت تنوي نشر التطبيق للجمهور، مرّر طلبات Whisper عبر خادم وسيط (Backend Proxy) بدلاً من تضمين المفتاح داخل التطبيق.

