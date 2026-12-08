## PATCH http://localhost:35071/echo → 200 OK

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
date: Tue, 08 Dec 2026 12:08:59 GMT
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
curl 'http://localhost:35071/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
