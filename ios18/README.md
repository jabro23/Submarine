# Submarine 0.3.154 для iOS 18+

Откройте `ios/Submarine.xcodeproj` на Mac. Минимальная версия системы — iOS 18.0. Схема `Submarine` запускает нативную сборку. Схема `Submarine-KMP` подключает `SubmarineShared` к тому же приложению и использует общие Compose-экраны приветствия и создания профиля. Выбор фото, сохранение профиля и пуши передаются нативному коду iOS. Параметры ICE и SDP в схеме KMP берутся из перенесённого Kotlin-модуля. Актуальный сайт спутника находится в `../push-companion`, сервер — в `../submarine_push`.

Для `Submarine-KMP` нужны Xcode с iOS SDK, JDK 21 и доступ Gradle к репозиториям зависимостей. Проверки общего модуля запускаются из `kmp-port` командой `sh ./gradlew :shared:jvmTest`. Для сборки симулятора на Intel используйте `:shared:linkDebugFrameworkIosX64`, на Apple Silicon — `:shared:linkDebugFrameworkIosSimulatorArm64`.

Файл `ios/Submarine/FirebaseResources/GoogleService-Info.plist` скопирован из прежнего iOS-проекта и исключён из Git. Идентификатор приложения сохранён. Для получения реальных пушей на iPhone нужна подпись с Push Notifications и параметр `SUBMARINE_APNS_ENTITLEMENTS=Submarine-APNs.entitlements`. Для доставки через Relay нужен действующий билет.
