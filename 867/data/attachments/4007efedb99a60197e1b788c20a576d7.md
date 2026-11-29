## PATCH http://localhost:43059/echo → 200 OK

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
date: Sun, 29 Nov 2026 14:07:14 GMT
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
curl 'http://localhost:43059/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
