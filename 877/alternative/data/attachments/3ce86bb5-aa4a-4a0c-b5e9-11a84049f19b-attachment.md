## GET http://localhost:41723/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Tue, 01 Dec 2026 17:52:37 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:41723/health' \
  -H 'Authorization: Bearer test-token'
```
