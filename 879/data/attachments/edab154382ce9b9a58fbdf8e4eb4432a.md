## PATCH http://localhost:41771/echo → 200 OK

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
date: Thu, 03 Dec 2026 15:52:29 GMT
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
curl 'http://localhost:41771/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
