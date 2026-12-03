## GET http://localhost:33633/health → 200 OK

### Request Headers
```
X-Service: users
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 03 Dec 2026 15:52:34 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:33633/health' \
  -H 'X-Service: users'
```
