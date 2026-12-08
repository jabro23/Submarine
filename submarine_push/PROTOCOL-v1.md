# Протокол Submarine Push Relay v1 для Android

## Идентичность и Firebase Auth

Описание от команды `init` имеет версию 1 и содержит `relayId` (32 строчные hex-цифры), `databaseUrl`, `relayPublicKey` (32 сырых байта X25519 в base64url), `authProjectId`, `fcmProjectId` и `androidPackage`. Получите описание через подтверждённый канал и закрепите ключ Relay. Публичные параметры Android Firebase, включая API key, application ID и sender ID, передаются отдельно. Сессию Firebase Auth и запись RTDB выполняйте для `authProjectId`. FCM-токен получайте для `fcmProjectId`. При разных проектах настройте отдельные экземпляры FirebaseApp либо сборку с нужной конфигурацией FCM.

`uid = hex_lower(SHA256(DER SubjectPublicKeyInfo))` основного ключа P-256. Это идентификатор класса `Identity` Submarine. Используйте `Identity.sign(bytes)`: обычная подпись — DER ECDSA с SHA-256. Для перенесённого профиля допустим формат делегата Submarine: ASCII `SMT1`, двухбайтовая big-endian длина DER сертификата, сертификат (до 1536 байт) и DER ECDSA-подпись. Сертификат должен иметь CN `Submarine Profile Transfer v1`, ключ P-256, действующий срок и подпись ECDSA/SHA-256 основного ключа.

Для зачисления подпишите ASCII-последовательность из четырёх строк, разделённых байтами LF без завершающего LF:

```text
submarine-push/enroll/v1
<relayId>
<uid>
<64 строчные hex-цифры одноразового вызова>
```

Передайте оператору два файла с base64url без `=`: SPKI и подпись. Оператор выдаёт Firebase Custom Token. Обменяйте его через `FirebaseAuth.signInWithCustomToken` или REST `accounts:signInWithCustomToken` с `returnSecureToken: true`. Для записи используйте Firebase ID token от этой сессии. Проверьте соответствие Firebase UID ключу Submarine и `spr_relay` выбранному Relay. Значение `spr_epoch` из ID token — 32 строчные hex-цифры действующего допуска. Firebase SDK автоматически обновляет ID token. Сессия, Custom Token и URL с `auth` должны оставаться закрытыми. [Firebase Android Custom Auth](https://firebase.google.com/docs/auth/android/custom-auth) · [Firebase Auth REST](https://firebase.google.com/docs/reference/rest/auth)

## Формат записи

Запишите через `setValue` или REST `PUT` по адресу:

```text
<databaseUrl>/spr_v1/<relayId>/queue/<uid>/<slot>.json?auth=<Firebase ID token>
```

Тело — один объект `{"request": {...}}`. Допустим один ожидающий запрос в каждом слоте.

| Слот | `op` | `target` | `box` | Максимум `exp - iat` | Пауза после очистки |
|---|---|---|---|---|---|
| `register` | `register`, `revoke` | собственный UID | зашифрованный токен либо пустая строка при отзыве | 120 с | 10 с |
| `call` | `call` | UID получателя с разрешением call | пустая строка | 25 с | 5 с |
| `wake` | `wake` | UID получателя с разрешением wake | пустая строка | 120 с | 3 с |

Точные поля внутри `request`: `epoch` из `spr_epoch`, `id` (16 случайных байт в 32 строчных hex-цифрах), `op`, `target` (64 строчные hex-цифры), `iat` и `exp` (целые Unix-миллисекунды), `box` (до 1500 символов), `sig` (подпись в base64url без дополнения, до 2200 символов). Допустимый уход `iat` вперёд до 5 с. Требуются `exp > iat` и `exp > now`. Остальные поля запрещены. Порядок полей JSON произвольный.

Сформируйте `context` из следующих ASCII-строк с одним LF между строками и без завершающего LF. Числа задаются десятичными цифрами без ведущих нулей.

```text
submarine-push/request/v1
<relayId>
<uid>
<slot>
<epoch>
<id>
<op>
<target>
<iat>
<exp>
```

Подпишите `context || 0x0A || ASCII(box)`. При пустом `box` подписываемая последовательность заканчивается LF. Запрос не содержит идентификатор вызова из основного транспорта, имена либо данные переписки.

## Регистрация токена

Для каждой регистрации создайте временную пару X25519 и случайный 12-байтовый nonce. Вычислите shared secret с закреплённым ключом Relay, затем выведите 32-байтовый ключ через HKDF-SHA-256 с отсутствующей солью и ASCII `info = submarine-push/token/v1`. Зашифруйте ASCII FCM-токен через AES-256-GCM с AAD, равными точным байтам `context`, и 16-байтовым тегом. Значение `box` — base64url без дополнения от `ephemeralPublicRaw[32] || nonce[12] || ciphertext || tag[16]`. Relay принимает токен длиной 20–1024 символа алфавита `[A-Za-z0-9_:.-]`.

При `onNewToken` и смене сессии отправьте новую регистрацию. Более новый `iat` вытесняет прежнюю запись. Для отзыва отправьте подписанный `revoke` с пустым `box`, затем выйдите из Firebase Auth и удалите FCM-токен через SDK. Если отправить отзыв не удалось, используйте `member-off` через оператора. Две установки с одним основным ключом разделяют слот регистрации.

## Повторы, лимиты и приём сигнала

Успешная запись подтверждает приём RTDB. Очередь закрыта для чтения, отдельных квитанций нет. При неопределённом исходе повторите тот же запрос с тем же ID в пределах TTL с задержкой и jitter. Храните до одного ожидающего запроса на слот, заменяйте ожидающую регистрацию свежим токеном и объединяйте пробуждения. Просроченный вызов отбрасывайте. Relay может поглотить запрос либо удалить его при достижении [антиспам-лимита](README.md#защита-от-спама).

FCM передаёт три строковых поля `spr_v = "1"`, `kind = "wake" | "call"`, `event_id` (32 строчные hex-цифры). Relay вычисляет стабильный event ID из SHA-256 от `uid:epoch:slot:id`, используя первые 32 строчные hex-цифры. Для звонков используется HIGH без заданного collapse key. Для пробуждения используется NORMAL с collapse key `spr_wake`. TTL FCM вычисляется из остатка срока запроса. Android дедуплицирует `event_id`, синхронизируется через основной транспорт и проверяет актуальность вызова перед отображением. Приложение должно синхронизироваться и при возвращении в активное состояние. Порядок, своевременность, доставка и строгая однократность не гарантируются. [FCM Android priority](https://firebase.google.com/docs/cloud-messaging/android/message-priority) · [FCM delivery](https://firebase.google.com/docs/cloud-messaging/understand-delivery)
