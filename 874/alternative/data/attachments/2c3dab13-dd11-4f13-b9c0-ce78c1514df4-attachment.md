## GET http://localhost:42563/health → 200 OK

### Request Headers
```
X-Service: users
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Tue, 01 Dec 2026 15:26:51 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:42563/health' \
  -H 'X-Service: users'
```
