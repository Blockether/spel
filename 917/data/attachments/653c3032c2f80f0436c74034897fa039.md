## GET http://localhost:39119/health → 200 OK

### Request Headers
```
X-Service: users
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 18 Dec 2026 19:56:20 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:39119/health' \
  -H 'X-Service: users'
```
