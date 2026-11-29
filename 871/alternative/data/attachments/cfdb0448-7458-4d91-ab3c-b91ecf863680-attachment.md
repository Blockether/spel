## GET http://localhost:46743/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Sun, 29 Nov 2026 23:02:17 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:46743/health' \
  -H 'X-Service: billing'
```
