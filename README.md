# DubLive – ترجمة ودبلجة فورية للأفلام إلى العربية
أندرويد 10 فأحدث. يلزم مفتاح Gemini API من https://aistudio.google.com

## إخراج APK
- Android Studio: Open ثم Build > Build APK(s)
- GitHub: ارفع **محتويات** المجلد (مع .github)، ثم Actions > آخر تشغيل > Artifacts > DubLive-apk

## الوضع المجاني
بلا مفتاح API. يحتاج إنترنت في أول تشغيل لكل لغة لتنزيل النماذج. اضغط إيقاف ثم بدء بعد تغيير الإعدادات.

## التحديث دون حذف
للبناء المحلي: انسخ dublive.jks و keystore.properties إلى جذر المشروع.
لـ GitHub: Settings > Secrets and variables > Actions، وأضف KEYSTORE_BASE64 و KEYSTORE_PASSWORD.
لا ترفع ملفي المفتاح إلى GitHub.
