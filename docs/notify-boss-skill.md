# Notify boss (skill reference)

Send a message to the boss through Telegram and, optionally, later read back the answer the boss
gave. Useful for a tool/skill that needs to ask something and get a human answer back
asynchronously.

## 1. Send a message

```
POST /notify/boss
Content-Type: application/json

{
  "text": "¿Apruebas el pago de la factura de luz (82,30€)?",
  "attachmentPath": "/opt/servant/invoices/luz-2026-12.pdf"
}
```

- `text` (string, required): the message to send to the boss.
- `attachmentPath` (string, optional): absolute path of a file **already reachable by the
  Servant process** (same machine/container, or a shared volume). If present, it is attached to
  the Telegram message. Any file type is supported (PDF, image, etc.), not just video.

Response (`200`):

```json
{
  "success": true,
  "id": "42",
  "message": "Consulta GET /message/42 para conocer la respuesta del usuario."
}
```

Keep the `id` to poll for the answer. Error responses (`400`/`500`) look like
`{"success": false, "message": "..."}`.

## 2. Read the answer back

```
GET /message/42
```

Response (`200`):

```json
{
  "success": true,
  "data": {
    "id": 42,
    "text": "¿Apruebas el pago de la factura de luz (82,30€)?",
    "attachmentPath": "/opt/servant/invoices/luz-2026-12.pdf",
    "sentAt": 1764866123000,
    "answered": true,
    "answer": "si, adelante",
    "answeredAt": 1764866210000,
    "answeredBy": "boss"
  }
}
```

- `answered`: `false` until the boss replies; poll this endpoint until it flips to `true`.
- `answer`: the boss's reply, as plain text. If the boss replied with a **voice message**, this is
  the automatic transcription of it (same transcription mechanism used elsewhere in Servant), not
  the audio itself.
- `answeredAt` / `answeredBy`: when the answer arrived and which configured user answered it.
  Both are `null` while `answered` is `false`.

If `id` doesn't exist, the response is `404` with `{"success": false, "message": "..."}`.

## Notes / limitations

- The boss must answer by **replying** (Telegram "reply to") to the message Servant sent — a
  plain, unrelated message in the chat is not picked up as an answer to a specific question.
- There's no timeout: a message stays `answered: false` forever until the boss replies. If the
  caller needs a timeout, it should poll `GET /message/:id` and give up after its own deadline.
