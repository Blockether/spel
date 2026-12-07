## GET http://localhost:35013/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Mon, 07 Dec 2026 23:06:44 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:35013/health' \
  -H 'Authorization: Bearer test-token'
```
