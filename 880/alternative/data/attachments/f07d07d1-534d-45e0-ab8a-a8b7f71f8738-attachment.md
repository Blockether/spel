## PATCH http://localhost:34935/echo → 200 OK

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
date: Fri, 04 Dec 2026 05:48:23 GMT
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
curl 'http://localhost:34935/echo' \
  -X PATCH \
  -d '{
  "email": "alice3@example.org"
}'
```
