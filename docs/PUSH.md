# Push-пробуждение Android

Для актуального Relay v2, собственного Firebase и уведомлений Android/iOS через Web Push используйте [новую пошаговую инструкцию](FIREBASE-SETUP.md).

Текущая интеграция использует [RTDB Relay v2](../submarine_push/OPENWRT-V2.md) и исходящие соединения OpenWrt. Разделы ниже относятся к архивному эксперименту и не применяются при установке v2.

Инструкция относится к экспериментальному пререлизу v0.3.14. Начиная с v0.3.15 Android-приложение использует фоновый обмен через Диск без Firebase.

Push сообщает Submarine о новом событии. Текст сообщения, SDP звонка, ключи шифрования и токены Яндекс Диска по-прежнему идут по действующему защищённому маршруту. Push отправляется после публикации зашифрованного пакета на Диске. Если прямой обмен уже завершается успешно, в дополнительном пробуждении нет необходимости.

Для звонка Firebase доставляет короткий сигнал с высоким приоритетом. Android-клиент проверяет подпись и срок действия самого приглашения при получении пакета с Диска. Пока звонок ожидает ответа, временная служба принимает сигналы завершения. Принятие звонка и доступ к микрофону по-прежнему требуют действий пользователя.

## Развёртывание

1. Создайте проект в [консоли Firebase](https://console.firebase.google.com/) и добавьте Android-приложение с именем пакета `app.submarine`. Скачайте его `google-services.json` и положите в `.firebase/google-services.json` в корне исходников. Папка исключена из Git. Для тестовой сборки с отдельным applicationId зарегистрируйте её точное имя отдельно.
2. Откройте настройки проекта Firebase, вкладку **Cloud Messaging**, и убедитесь, что включён **Firebase Cloud Messaging API (V1)**. Создайте сервисный аккаунт с разрешением отправки FCM и сохраните его JSON как `/etc/submarine-push/firebase.json` на OpenWrt. Этот файл содержит закрытый ключ и остаётся на роутере. ID проекта берётся из файла, если не задан отдельно. [FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api)
3. Нужны Python 3, `sqlite3`, установленные корневые сертификаты и `cryptography>=42`. Запустите `python3 scripts/push_relay.py --db /var/lib/submarine/push.sqlite3 --credentials /защищённый/путь/firebase.json`. Для уже настроенного обратного прокси используйте localhost:8791 через HTTPS. Без прокси можно передать доверенную цепочку и ключ через `--tls-cert` и `--tls-key`.
4. Сборка берёт настройки из `.firebase/google-services.json`. Для CI можно задать их через `SUBMARINE_FIREBASE_APP_ID`, `SUBMARINE_FIREBASE_API_KEY`, `SUBMARINE_FIREBASE_PROJECT_ID`, `SUBMARINE_FIREBASE_SENDER_ID`. Переменная `SUBMARINE_PUSH_RELAY` задаёт необязательный адрес по умолчанию. Без реквизитов Firebase основной APK собирается без Google Push.
5. Передайте пользователям один HTTPS-адрес. В **Настройки → Уведомления и связь → Сервер push-уведомлений** выберите сервер по умолчанию, если он задан в сборке, или введите адрес своего сервера и нажмите **Подключиться**. Дождитесь статуса **Устройство зарегистрировано**. У разных профилей на одном сервере отдельные регистрации. Сервер и сборка для пользователей должны использовать один Firebase-проект.

Сервер сверяет цифровую подпись профиля и разрешение получателя на сигнал от этого отправителя. Он хранит регистрационный токен устройства и хеши разрешённых пар на срок до семи дней с последнего обновления регистрации. Отключение push удаляет регистрацию при доступной сети. Сообщения отправляются с обычным приоритетом FCM, звонки имеют короткий срок доставки.

Доступность HTTPS-сервера, FCM и Яндекс Диска проверяется независимо. Если FCM уже доставил сигнал, а Диск временно недоступен, приложение повторяет получение в пределах окна пробуждения. При выключенной постоянной фоновой связи периодическую проверку планирует Android.

## OpenWrt

Если на роутере уже работает Submarine Bot, можно использовать те же Python и `cryptography`. Скопируйте `push_relay.py` в `/etc/submarine-push/`, а `submarine-push.init` в `/etc/init.d/submarine-push`. Рядом со скриптом разместите `firebase.json`. Для туннеля на роутере сервис слушает `127.0.0.1:8791`. При прямом доступе с публичного IP разместите также `fullchain.pem` и `privkey.pem` для домена. При наличии обоих файлов сервис включает TLS на порту 8791.

```sh
adduser -D -H -s /bin/false submarine-push
mkdir -p /etc/submarine-push/state
chmod 750 /etc/submarine-push
chmod 700 /etc/submarine-push/state
chmod 600 /etc/submarine-push/firebase.json
chmod 644 /etc/submarine-push/push_relay.py
chown root:submarine-push /etc/submarine-push
chown submarine-push /etc/submarine-push/state /etc/submarine-push/firebase.json
if [ -f /etc/submarine-push/privkey.pem ]; then
    chmod 600 /etc/submarine-push/privkey.pem
    chown submarine-push /etc/submarine-push/privkey.pem
fi
chmod 755 /etc/init.d/submarine-push
/etc/init.d/submarine-push enable
/etc/init.d/submarine-push start
logread -e submarine-push
```

С публичным IP можно привязать имя через DNS или DDNS и открыть только порт сервиса. За CGNAT можно использовать постоянный исходящий туннель. Например, Cloudflare Tunnel публикует имя вашего домена и направляет HTTPS-запросы на локальный `http://127.0.0.1:8791`. Тогда пользователи вводят имя туннеля. Для сети с белыми списками отдельно проверьте доступность выбранного домена с мобильного интернета. Сервис ограничивает количество одновременных запросов шестью. При использовании прокси дополнительно ограничьте частоту запросов и размер их тела. [Cloudflare Tunnel](https://developers.cloudflare.com/tunnel/) · [Настройка FCM HTTP v1](https://firebase.google.com/docs/cloud-messaging/send/v1-api)

### Постоянный адрес за CGNAT

1. Добавьте свой домен в Cloudflare. В **Networking → Tunnels** создайте управляемый туннель `submarine-push`. В **Routes → Add route → Published application** задайте поддомен `push` и URL сервиса `http://127.0.0.1:8791`. Публичный адрес будет вида `https://push.example.org`. [Создание туннеля](https://developers.cloudflare.com/cloudflare-one/networks/connectors/cloudflare-tunnel/get-started/create-remote-tunnel/)
2. Проверьте свободное место через `df -h /overlay`, затем установите `apk add cloudflared` на OpenWrt 25.12. Сохраните токен туннеля из Cloudflare в `/etc/submarine-push/tunnel-token`. Скопируйте `scripts/submarine-push-tunnel.init` в `/etc/init.d/submarine-push-tunnel` и запустите службу.

   ```sh
   chown root:root /etc/submarine-push/tunnel-token
   chmod 600 /etc/submarine-push/tunnel-token
   chmod 755 /etc/init.d/submarine-push-tunnel
   /etc/init.d/submarine-push-tunnel enable
   /etc/init.d/submarine-push-tunnel start
   logread -e cloudflared
   ```

3. С компьютера или телефона на другой сети отправьте пустой запрос по публичному адресу. Ожидается HTTP 400. Это подтверждает доступ к сервису, который отклонил запрос без подписи.

   ```sh
   curl -i -H 'Content-Type: application/json' --data '{}' https://push.example.org/v1
   ```

4. Установите APK с Firebase на два телефона, укажите один адрес и дождитесь регистрации на обоих. Сверните Submarine на телефоне-получателе. С другого телефона отправьте сообщение через Диск, затем совершите вызов. Повторите проверку с мобильной сетью, где требуется работа через белые списки.

### Публикация временного адреса Quick Tunnel

Скопируйте `scripts/push_endpoint_publish.py` в `/root/` рядом с используемыми ботом файлами `router_bot.py` и `meshcore_data.py`. Скрипт использует тот же экспорт `/root/submarine-bot-json/submarine-bot.sbot` и его пароль. Профиль открывается для чтения. Токен Яндекса используется только для записи и публикации отдельной папки `app:/submarine-push-discovery-v1`. Файлы, база и папка обмена бота остаются на своих местах. После обновления токена замените общий `.sbot`, и скрипт прочитает его при следующей публикации. Ключ FCM `firebase.json` по-прежнему нужен отдельно серверу `push_relay.py`.

Пока локальный push-сервер слушает `127.0.0.1:8791`, запустите скрипт. По умолчанию он сам запускает `cloudflared`, публикует полученный адрес после проверки и продлевает запись каждый час. Если в `router_bot.py` уже указан `CONFIG_PASSWORD`, его можно использовать без повторного ввода. Для запуска службой также подходит существующий закрытый файл пароля `--password-file`.

```sh
python3 -u /root/push_endpoint_publish.py --non-interactive
```

Если `cloudflared` завершает регистрацию по QUIC с ошибкой `control stream error: context deadline exceeded`, запустите издатель с `--protocol http2`. Он запустит туннель через TCP.

Если Quick Tunnel уже работает, можно опубликовать его адрес однократно. Запись действует сутки, периодическое продление в этом режиме не запускается.

```sh
python3 -u /root/push_endpoint_publish.py --url 'https://АДРЕС.trycloudflare.com'
```

Скрипт выводит публичную ссылку на отдельную папку и открытый ключ Ed25519. Закрытый ключ создаётся в `/root/submarine-push/endpoint-signing.pem`. Сохраните его для будущих публикаций. В файле `push-endpoint.json` лежат поля `signed` и `signature` в base64url без дополнения. Первое поле содержит точные UTF-8 байты JSON с `version`, `url`, `issuedAt` и `expiresAt` (Unix-секунды). Подпись вычисляется над этими байтами. Будущий клиент должен получать открытый ключ отдельно от файла, проверять подпись и срок действия и отклонять записи старше уже принятой. В v0.3.14 адрес Quick Tunnel вводится вручную.
