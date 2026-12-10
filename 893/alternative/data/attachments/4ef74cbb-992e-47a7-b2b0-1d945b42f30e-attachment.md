## PATCH http://localhost:33541/echo → 200 OK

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
date: Thu, 10 Dec 2026 00:46:35 GMT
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
curl 'http://localhost:33541/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
