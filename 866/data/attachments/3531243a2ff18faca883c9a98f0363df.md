## GET http://localhost:40295/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Sat, 28 Nov 2026 19:07:40 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:40295/health' \
  -H 'X-Service: billing'
```
