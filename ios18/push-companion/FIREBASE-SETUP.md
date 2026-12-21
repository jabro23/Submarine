# Собственный Firebase для Submarine 0.3.154 (Android и iOS 18+)

## 1. Что требуется

Владелец сервиса создаёт проект в Google Firebase и разворачивает Relay v2 на своём OpenWrt или Linux-сервере. Submarine продолжает обмениваться зашифрованными сообщениями через свои транспорты. Firebase RTDB передаёт служебные сигналы и заявки, а Relay проверяет подпись отправителя, авторизацию получателя и доставляет уведомление.

- **Android:** Firebase Cloud Messaging (FCM).
- **iOS с платным Apple Developer:** FCM через APNs, с ключом Apple и подписью приложения с Push Notifications.
- **iOS с Personal Team:** PWA Submarine Push, опубликованная по HTTPS. Relay отправляет Web Push непосредственно в Apple Web Push, а PWA открывает нативный Submarine. Уведомления требуют подписки PWA на экране «Домой». На iOS 18 потребуется явное нажатие на входящее уведомление для открытия приложения. Автоматический переход с иконки используется, когда iOS разрешает URL-схему.

Комплект `Submarine-Firebase-Setup-0.3.154.zip` содержит актуальный Relay, полный набор зависимых Python-модулей, установщик OpenWrt, настройки RTDB, конфигурационный шаблон и исходники PWA. Все приведённые ниже значения с `YOUR-PROJECT`, `ROUTER_IP` и `OPERATOR_PROFILE` замените своими.

Пример существующего проекта — `submarine-a3129`. Для независимого проекта используйте новое уникальное имя, например `submarine-myhome-2026`, и его собственный адрес RTDB, а не адрес проекта примера. Чтобы два телефона могли будить друг друга через Relay, зарегистрируйте оба в одном экземпляре Relay. Обмен сообщениями между разными Relay продолжит работать обычными транспортами, но удалённое пробуждение между ними не предусмотрено.

## 2. Создайте проект Firebase

1. Войдите в [Firebase Console](https://console.firebase.google.com/) со своим аккаунтом Google.
2. Нажмите **Создать проект / Add project**. Укажите имя и подтверждаемый уникальный Project ID. Сохраните Project ID, он потребуется на сервере и в команде публикации PWA. Google Analytics можно выключить — Submarine использует Authentication, RTDB и доставку уведомлений.
3. В **Build → Authentication** нажмите **Get started**. Relay использует собственные подписанные custom tokens, поэтому провайдер Google, email или анонимный вход для этой схемы не требуется. [Документация custom tokens](https://firebase.google.com/docs/auth/admin/create-custom-tokens).
4. В **Build → Realtime Database** нажмите **Create Database**. Выберите регион, например `europe-west1`, и режим **Locked mode / Закрытый режим**. Скопируйте полный HTTPS-адрес базы из консоли. Например, `https://submarine-myhome-2026-default-rtdb.europe-west1.firebasedatabase.app`. [Документация RTDB](https://firebase.google.com/docs/database/ios/start).
5. Откройте вкладку **Rules**, скопируйте содержимое `relay/database-v2.rules.json` из комплекта и нажмите **Publish**. Корневые `.read` и `.write` должны оставаться `false`. В существующей общей базе объедините только ветку `spr_v2` с вашими правилами, сохранив другие области. [Документация правил](https://firebase.google.com/docs/database/security).
6. В **Project settings → Cloud Messaging** проверьте, что Firebase Cloud Messaging API (HTTP v1) включён. Если консоль предлагает включить API, откройте Google Cloud Console для вашего проекта. Для авторизации запросов Relay потребуются права доступа к RTDB и отправки FCM. [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api).

Не предоставляйте всем клиентам полный доступ к базе (`.read: true`, `.write: true`). Встроенный протокол использует закрытые очереди конкретных устройств и короткоживущие токены.

## 3. Зарегистрируйте приложения в Firebase

### iOS

1. Откройте **Project settings → General → Your apps → Add app → Apple / iOS**.
2. Для текущей версии Submarine укажите **Bundle ID `app.submarine.ios`**. Если вы изменили Bundle ID в Xcode, зарегистрируйте именно фактический идентификатор, с учётом регистра букв. Название приложения произвольное, App Store ID можете оставить пустым.
3. Нажмите **Register app**, скачайте `GoogleService-Info.plist`.
4. Сохраните файл. В нём должны присутствовать `PROJECT_ID`, `GOOGLE_APP_ID`, `GCM_SENDER_ID`, `API_KEY`, `BUNDLE_ID`. SDK FirebaseCore и FirebaseMessaging уже подключены к исходникам Submarine. [Официальная инструкция Apple Firebase](https://firebase.google.com/docs/ios/setup).

### Android, если требуется

1. В том же Firebase-проекте добавьте приложение Android с package name `app.submarine`. Если собираете вариант `app.submarine.audit` или изменённый applicationId, добавьте отдельное приложение для точного имени.
2. Скачайте `google-services.json`.
3. В исходниках Android Submarine положите файл именно в `.firebase/google-services.json` в корне репозитория. В этой версии проект сам читает файл в `app/build.gradle.kts`. Для обычного FCM SHA-1/SHA-256 ключа подписи не обязательны, если вы используете только custom tokens и уведомления.

## 4. Ключ сервисного аккаунта для Relay

1. В Firebase Console откройте **Project settings → Service accounts → Firebase Admin SDK**.
2. Нажмите **Generate new private key**, сохраните скачанный JSON как `service-account.json`. При необходимости администратор Google Cloud должен разрешить создание ключа и предоставить сервисному аккаунту права RTDB и Firebase Cloud Messaging API Admin. [Документация сервисного аккаунта](https://firebase.google.com/docs/admin/setup).
3. JSON сервисного аккаунта относится к серверу. `GoogleService-Info.plist` и `google-services.json` относятся к клиентам. Ключ сервисного аккаунта нельзя вкладывать в IPA, APK, PWA или GitHub. В PWA также не размещаются приватные VAPID- и Relay-ключи.
4. Проверьте, что API key в клиентском конфиге позволяет обращения к Identity Toolkit и Secure Token API. Если ограничиваете ключ по приложению, укажите его реальный Bundle ID или Android package. При диагностике проверяйте конкретные API и ограничения ключа.

## 5. Разверните Relay на OpenWrt

Для нового экземпляра используйте чистую папку состояния и новый собственный Firebase. Если на роутере уже работает Relay с другим проектом, сделайте резервную копию `config.json`, `service-account.json`, каталога `state/` и файла службы. Прежняя БД содержит привязку к дескриптору прежнего Relay. Замена проекта требует отдельного состояния и новых билетов. Не подменяйте конфигурацию действующей службы без планирования миграции.

Распакуйте комплект на компьютере. На роутере нужны работающие Python 3, `requests`, `cryptography` и SQLite. Проверьте командой:

```sh
python3 -B -c 'import requests, sqlite3; from cryptography.hazmat.primitives.asymmetric import x25519, ed25519'
```

Если модули отсутствуют, установите их из репозитория пакетов вашей версии OpenWrt. При наличии `opkg` это обычно `python3`, `python3-requests`, `python3-cryptography`, `python3-sqlite3`, `ca-bundle`. Имена и доступность проверяйте в списке пакетов вашего роутера. Relay использует исходящие HTTPS к Google и Apple, поэтому пробрасывать входящий порт не нужно.

На компьютере:

```sh
ssh root@ROUTER_IP 'mkdir -p /root/submarine_push /root/submarine-push-package; chmod 700 /root/submarine_push'
scp -O -r relay/. root@ROUTER_IP:/root/submarine-push-package/
scp -O service-account.json root@ROUTER_IP:/root/submarine_push/service-account.json
```

В SSH-сеансе **на роутере** создайте конфигурацию с вашим адресом базы. Подставьте два настоящих значения из Firebase Console. Не запускайте приведённый блок поверх существующего `config.json`.

```sh
cd /root/submarine-push-package
chmod 600 /root/submarine_push/service-account.json
PROJECT_ID='submarine-myhome-2026'
DATABASE_URL='https://submarine-myhome-2026-default-rtdb.europe-west1.firebasedatabase.app'
python3 - "$PROJECT_ID" "$DATABASE_URL" <<'PY'
import json, secrets, sys, pathlib
config = json.loads(pathlib.Path('config.example.json').read_text())
config.update(relay_id=secrets.token_hex(16), auth_project_id=sys.argv[1],
              fcm_project_id=sys.argv[1], database_url=sys.argv[2].rstrip('/'))
path = pathlib.Path('/root/submarine_push/config.json')
with path.open('x') as f:
    json.dump(config, f, indent=2)
path.chmod(0o600)
PY
sh install-v2.sh
/etc/init.d/submarine_push enable
/etc/init.d/submarine_push start
/etc/init.d/submarine_push status
```

Установщик создаёт свои X25519 и Ed25519 ключи в каталоге `state`, локальную SQLite и открытый `state/relay-descriptor.json`. Он также устанавливает `web_push.py`, необходимый для PWA. Для проверки дождитесь первого heartbeat и выполните:

```sh
cd /root/submarine_push
python3 -B diagnose-v2.py
python3 -B relay_v2.py status
logread -e submarine_push | tail -n 25
```

Ожидаем `RTDB OAuth, descriptor and signed heartbeat OK` и `FCM OAuth OK`. Если есть ошибка IAM, проверьте разделы Auth, RTDB, Cloud Messaging и сервисный аккаунт. При смене проекта `relay binding` означает, что был переиспользован каталог состояния другого Relay.

Для Linux с Python 3 эти же модули работают как исходящий процесс, если в `config.json` указаны доступные абсолютные пути. Инициализация `python3 relay_v2.py --config /путь/config.json init`, затем `python3 relay_v2.py --config /путь/config.json run`. Для постоянного запуска используйте менеджер служб своего сервера.

## 6. Выпустите первый билет Relay

Пока нет оператора регистрации, вы можете вручную выдавать билеты на каждый телефон.

```sh
cd /root/submarine_push
mkdir -m 700 -p tickets
python3 -B relay_v2.py tickets /root/submarine_push/tickets --count 1
ls /root/submarine_push/tickets
```

Содержимое нужного `ticket-*.json` надо поставить после префикса `submarine-push-v2:` (в одну строку). Например, на роутере:

```sh
python3 - /root/submarine_push/tickets/ticket-ИМЯ_ФАЙЛА.json <<'PY'
import json, pathlib, sys
print('submarine-push-v2:' + json.dumps(json.loads(pathlib.Path(sys.argv[1]).read_text()), separators=(',', ':')))
PY
```

`ИМЯ_ФАЙЛА` замените фактическим ID. Строка содержит короткоживущий токен, поэтому передавайте её только владельцу конкретного телефона, не публикуйте. Первичный билет действителен примерно 50 минут. После подтверждённой регистрации клиент получает продлеваемый срок аренды Relay.

Для подключения нескольких телефонов выпускайте отдельный билет на каждый. При необходимости токен может быть передан через QR с инструментом `scripts/pair-push-relay.py` в Android-репозитории. iOS 0.3.154 предоставляет ручную вставку билета.

## 7. Опубликуйте собственный Submarine Push (PWA)

В комплекте уже есть `firebase.json` и каталог `site`. Веб-спутник использует Push API и VAPID, не требует `firebaseConfig` JavaScript, Google-аккаунта пользователя или регистрации отдельного веб-приложения Firebase.

На Mac или Windows установите Node.js и Firebase CLI. В корне распакованной папки, где лежит `firebase.json`, запустите:

```sh
npm install -g firebase-tools
firebase login
firebase projects:list
firebase deploy --only hosting --project submarine-myhome-2026
```

Замените Project ID на ваш. Первый раз можно открыть Hosting в консоли и нажать **Get started**, если раздел не активирован. Дополнительно выполнять `firebase init` не требуется, готовая конфигурация уже в комплекте. После публикации откройте `https://ВАШ-PROJECT-ID.web.app/`. Страница должна показывать Submarine Push и ссылку установки. [Инструкция Hosting](https://firebase.google.com/docs/hosting/quickstart).

## 8. Подключение iOS вручную (без изменения исходников)

1. Перенесите скачанный для своего проекта `GoogleService-Info.plist` в приложение **Файлы** на iPhone.
2. Откройте Submarine → **Настройки → Уведомления → Firebase и Relay → Загрузить настройки Firebase**. Или через **Настройки → Быстрая настройка → Подготовить пуши**.
3. Выберите файл. При смене проекта относительно встроенного Submarine сохранит новый конфиг и попросит полностью закрыть приложение и открыть заново. Удалять приложение и переписку не нужно. После этого должен появиться статус «Firebase настроен. Подключите Relay». Этот режим смены проекта добавлен в обновление 0.3.154. Если установлена более ранняя сборка, используйте обновлённую или способ из раздела 9.
4. Нажмите **Ввести билет Relay**, вставьте полную строку `submarine-push-v2:{...}` из раздела 6, подтвердите. При смене проекта требуется новый билет, связанный с новым Firebase. Если прежняя подписка больше не нужна, администратор прежнего Relay может отозвать её на сервере.
5. Откройте **Быстрая настройка → Пуш-уведомления → Создать PWA-спутник Submarine Push**. В поле **HTTPS-адрес спутника** введите свой адрес Hosting, например `https://submarine-myhome-2026.web.app/`.
6. Нажмите **Создать PWA-спутник Submarine Push**. Код появится на экране приложения и скопируется в буфер обмена. При необходимости кнопка «Скопировать код повторно» позволяет получить его до истечения 20 минут. В Safari откроется сайт спутника.
7. В Safari нажмите **Поделиться → На экран «Домой» → Добавить**. На iOS 26+ включите «Открывать как веб-приложение», если отображается этот переключатель. Затем откройте добавленную иконку **Submarine Push**.
8. Нажмите **Вставить код**, разрешите доступ к буферу обмена при системном запросе, затем **Разрешить уведомления**. Если вставка через кнопку недоступна, удерживайте поле и выберите «Вставить». После создания подписки поле кода исчезнет, останется **Завершить подключение в Submarine**.
9. Нажмите эту кнопку. Система может запросить разрешение открыть Submarine. В нативном клиенте дождитесь статусов **Relay подтвердил Web Push** и **Submarine Push подключён и готов к уведомлениям**.
10. Иконка PWA становится основной точкой входа. Native Submarine можно убрать в папку или Библиотеку приложений. Открывать через уведомление о звонке необходимо для ответа. Счётчик PWA предварительно увеличивается при входящем Web Push, а затем сверяется с фактическим числом непрочитанных событий нативного Submarine. При синхронизации через Relay могут появляться тихие уведомления о счётчике.

Поддержка Web Push на экране «Домой» доступна в iOS с версии 16.4. Для встроенного APNs не требуется PWA, но нужна соответствующая подписанная сборка. [WebKit Web Push](https://webkit.org/blog/13878/web-push-for-web-apps-on-ios-and-ipados/) · [Badging API](https://webkit.org/blog/14112/badging-for-home-screen-web-apps/).

## 9. Внедрение собственного Firebase непосредственно в iOS-исходники

В корне iOS-репозитория:

- `ios/Submarine/FirebaseResources/GoogleService-Info.plist` — замените своим клиентским конфигом, сохранив имя файла. Папка уже включена в ресурсы Xcode. При запуске конфиг загружается автоматически.
- `ios/Submarine/FirebaseResources/standard-push-channel.json` — открытый дескриптор нового Relay и отпечаток профиля оператора. Для ручных билетов файл можно убрать или заменить. Конфигурация из чужого Firebase игнорируется.
- `ios/Submarine-Info.plist` — ключ `SubmarinePushCompanionURL`, значение `https://ВАШ-PROJECT-ID.web.app/`. Если пересоздаёте проект через XcodeGen, добавьте или измените то же свойство `SubmarinePushCompanionURL` в разделе `info.properties` файла `ios/project.yml`.
- В `ios/project.yml` и `ios/Submarine.xcodeproj/project.pbxproj` Bundle ID по умолчанию `app.submarine.ios`. Если вы меняете его, обновите приложение Firebase, Widget Bundle ID и параметры подписи в Xcode. URL scheme `submarine` нужен для открытия приложения из PWA.

Откройте Xcode-проект `ios/Submarine.xcodeproj`, выберите `Submarine-KMP`, iPhone или Simulator. Для бесплатной подписи используйте Personal Team и вариант без APNs entitlement. Для PWA код конфигурации Firebase и URL сайта достаточно поменять в ресурсах. Ранее импортированный вручную файл имеет приоритет над встроенным, так как сохранён в Keychain. На существующем устройстве импортируйте соответствующий новый файл через настройки, чтобы перейти на него без удаления приложения.

## 10. Стандартная регистрация через своего оператора (необязательно)

Сначала зарегистрируйте телефон администратора через ручной билет. На сервере:

```sh
cd /root/submarine_push
python3 -B relay_v2.py devices
python3 -B relay_v2.py pairing-operator DEVICE_ID
python3 -B relay_v2.py mode manual
```

`DEVICE_ID` — ID зарегистрированного устройства оператора. В результатах `devices` у оператора также есть 64-символьный отпечаток `profile`. Для автоматического подключения по контактам нужен открытый `state/relay-descriptor.json`, который Relay создал при установке. Скопируйте **только** этот дескриптор на компьютер.

Создайте в исходниках iOS `ios/Submarine/FirebaseResources/standard-push-channel.json` командой из корня проекта:

```sh
python3 - /путь/relay-descriptor.json OPERATOR_PROFILE <<'PY'
import json, pathlib, re, sys
operator = sys.argv[2]
assert re.fullmatch('[a-f0-9]{64}', operator)
relay = json.loads(pathlib.Path(sys.argv[1]).read_text())
pathlib.Path('ios/Submarine/FirebaseResources/standard-push-channel.json').write_text(
    json.dumps({'relay': relay, 'operatorProfile': operator}, indent=2) + '\n')
PY
```

Другие телефоны добавляют профиль оператора в контакты, подключают Яндекс Диск и нажимают «Запросить подключение у оператора». Администратор одобряет заявки через Firebase Admin. Можно использовать режим автоматического одобрения из Firebase Admin в зависимости от разрешительных списков и выбранной политики Relay.

В Android-сборке используйте тот же `google-services.json`, соответствующий `app.submarine`, в `.firebase/`. Перед `./gradlew :app:assembleRelease` можно задать переменные `SUBMARINE_STANDARD_RELAY=/абсолютный/путь/relay-descriptor.json` и `SUBMARINE_PAIRING_OPERATOR=64-символьный_отпечаток`. Приложение Firebase Admin управляет сервером по SSH и не требует помещать JSON сервисного аккаунта в APK.

## 11. Нативные APNs, если есть платная учётная запись Apple Developer

Проверьте [Apple Developer](https://developer.apple.com/account/resources/identifiers/list) и зарегистрируйте App ID с включённой Push Notifications capability. Создайте APNs Auth Key `.p8` и запишите Key ID и Team ID. В Firebase Console откройте **Project settings → Cloud Messaging → Apple app configuration → APNs authentication key**, загрузите соответствующий ключ для development/production.

В Xcode выберите вашу платную команду, профиль provisioning с Push Notifications и укажите `SUBMARINE_APNS_ENTITLEMENTS=Submarine-APNs.entitlements` для сборки на физический iPhone. У проекта уже предусмотрено `aps-environment` для Debug/Release и фоновый режим `remote-notification`. Для виджетов проект также содержит вариант `Submarine-APNs-and-Widgets.entitlements`, если созданы необходимые App Groups. После выдачи билета Relay включите фоновую доставку и дождитесь «Relay подтвердил токен iOS». [Инструкция APNs в Firebase](https://firebase.google.com/docs/cloud-messaging/ios/get-started).

С Personal Team пользуйтесь PWA Satellite из раздела 8. Для PWA ключ `.p8`, provisioning Push Notifications и Apple Developer не нужны.

## 12. Проверка всей цепочки

На роутере:

```sh
/etc/init.d/submarine_push status
cd /root/submarine_push
python3 -B diagnose-v2.py
python3 -B relay_v2.py devices
python3 -B relay_v2.py test-push DEVICE_ID
```

На физическом iPhone откройте центр уведомлений и дождитесь теста. Проверьте сообщения с Android и iOS при закрытом приложении, входящий звонок, счётчик новых событий и его уменьшение после прочтения. В зависимости от состояния iOS точное количество событий может быть уточнено при следующей синхронизации. Для PWA тестовое уведомление не увеличивает счётчик. Firebase Admin Android может выполнить тот же тест через SSH.

Если Firebase настроен, но нет подтверждения Relay, сначала проверьте Project ID обоих конфигов, адрес RTDB, правила и срок билета. Ошибка `Relay подтвердил Web Push` при отсутствии доставки на экран «Домой» означает необходимость проверить разрешение уведомлений самого спутника в настройках iOS, действующую подписку PWA, время на сервере и доступ к `*.push.apple.com`.

Если PWA была установлена до обновления страницы, закройте её и откройте снова, чтобы Service Worker обновил ресурсы. Проверку Web Push и открытие URL-схемы на заблокированном iPhone нужно делать на реальном устройстве. Симулятор не гарантирует доставку Apple.
