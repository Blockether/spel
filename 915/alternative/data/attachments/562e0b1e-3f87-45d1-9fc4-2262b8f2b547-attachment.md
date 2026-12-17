## PATCH http://localhost:37101/echo → 200 OK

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
date: Thu, 17 Dec 2026 10:10:44 GMT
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
curl 'http://localhost:37101/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
