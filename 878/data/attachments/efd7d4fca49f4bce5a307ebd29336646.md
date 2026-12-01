## PATCH http://localhost:41947/echo → 200 OK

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
date: Tue, 01 Dec 2026 23:12:22 GMT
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
curl 'http://localhost:41947/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
