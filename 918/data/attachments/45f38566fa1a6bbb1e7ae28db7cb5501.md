## GET http://localhost:35155/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Mon, 28 Dec 2026 18:19:14 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:35155/health' \
  -H 'Authorization: Bearer test-token'
```
