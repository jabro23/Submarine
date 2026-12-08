# Submarine Push Relay v1 на OpenWrt

Комплект рассчитан на `/root/submarine_push/`, существующий `service-account.json` и установленные на роутере Python 3.9+, SQLite, requests и cryptography 42+. Для проверки с телефона нужен Android-клиент, поддерживающий [протокол RTDB v1](PROTOCOL-v1.md).

## 1. Перенесите архив

На компьютере откройте терминал в папке с архивом. Замените `192.168.1.1` на LAN-адрес роутера.

```sh
scp -O submarine-push-openwrt-v1.tar.gz root@192.168.1.1:/tmp/
ssh root@192.168.1.1
```

На роутере выполните:

```sh
umask 077
mkdir -p /root/submarine_push
chmod 700 /root/submarine_push
cd /root/submarine_push
tar -xzf /tmp/submarine-push-openwrt-v1.tar.gz
test -s service-account.json && chmod 600 service-account.json
python3 -c 'import sqlite3, requests, cryptography; print("Dependencies OK", cryptography.__version__)'
```

Если файл сервисного аккаунта отсутствует, загрузите его отдельно в `/root/submarine_push/service-account.json` через ваш доверенный SSH-канал и задайте права `600`. Ключ должен иметь доступ к RTDB и к отправке FCM в `submarine-a3129`.

## 2. Создайте конфигурацию

Скопируйте пример при первой установке. При обновлении используйте существующий `config.json` и прежний ID Relay.

```sh
test -f config.json || cp config.example.json config.json
python3 -c 'import secrets; print(secrets.token_hex(16))'
vi config.json
python3 push_relay.py init > relay-public.json
```

В `vi` замените значение `relay_id` с текстом `replace-with-...` на выведенные 32 символа. Остальные параметры примера уже указывают на `submarine-a3129`. Команда `init` создаст закрытое состояние и публичное описание для Android.

## 3. Проверьте Firebase и соединение

В Firebase Console сохраните копию текущих RTDB Rules. Для отдельной базы Relay после проверки в тестовом проекте опубликуйте `database.rules.json`. Для общей базы сначала проверьте, что корневые правила не дают клиентам доступ к `spr_v1`, затем добавьте только эту ветку с сохранением правил других разделов. При широком доступе у родительского узла используйте выделенный проект или сначала перенесите разрешения в нужные ветки. Убедитесь, что для проекта доступны Firebase Auth и FCM HTTP v1.

```sh
python3 diagnose.py
```

Ожидаются строки `RTDB OAuth OK`, `Relay key OK`, `RTDB isolated write, initial/update SSE and cleanup OK` и `FCM OAuth OK`. Для проверки права отправки на настоящий тестовый токен FCM запустите `python3 diagnose.py --fcm-token-file state/test-token` с закрытым файлом токена. Это проверка `validate_only`.

## 4. Включите службу

```sh
cp init.d/submarine_push /etc/init.d/submarine_push
chmod 755 /etc/init.d/submarine_push
/etc/init.d/submarine_push enable
/etc/init.d/submarine_push start
logread -e submarine_push
```

Проверьте строку `Relay started`. Если Python установлен по другому пути, обновите `/usr/bin/python3` в установленном init-скрипте.

## 5. Подключите два телефона

1. Передайте каждому телефону `relay-public.json` и параметры Android Firebase по доверенному каналу. Сверьте UID телефона с SHA-256 отпечатком его подтверждённого ключа Submarine.
2. Для каждого телефона выполните `python3 push_relay.py challenge UID` и передайте полученный вызов. Телефон возвращает SPKI и подпись в формате [протокола v1](PROTOCOL-v1.md). Выдайте токен сроком на пять минут командой `python3 push_relay.py enroll client-spki.txt client-proof.txt state/client.jwt`. Передайте файл закрытым каналом. Используйте отдельное имя JWT для каждого устройства.
3. Дождитесь входа телефонов через Firebase Custom Auth и записи регистраций FCM. С разрешения владельца получателя выполните `python3 push_relay.py allow SENDER_UID TARGET_UID wake` и при необходимости `python3 push_relay.py allow SENDER_UID TARGET_UID call`. Для обратного направления выдайте отдельное разрешение.
4. Сверните приложение у получателя. Проверьте пробуждение и звонок через основной транспорт Submarine. При ошибках проверьте `logread -e submarine_push`, синхронизацию часов и принадлежность Android FCM-токена к проекту `submarine-a3129`.
