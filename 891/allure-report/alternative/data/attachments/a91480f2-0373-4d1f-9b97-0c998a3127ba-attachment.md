## PATCH http://localhost:38279/echo → 200 OK

### Request Body
```json
{
  "email": "alice3@example.org"
}
```

### Response Headers
```
content-length: 71
content-type: application/json
date: Wed, 09 Dec 2026 22:17:56 GMT
```

### Response Body
```json
{
  "method": "PATCH",
  "path": "/echo",
  "body": {
    "email": "alice3@example.org"
  }
}
```

### cURL
```bash
curl 'http://localhost:38279/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
