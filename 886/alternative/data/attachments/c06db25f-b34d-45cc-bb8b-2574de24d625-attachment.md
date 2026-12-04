## GET http://localhost:33405/health → 200 OK

### Request Headers
```
X-Service: users
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 04 Dec 2026 18:10:26 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:33405/health' \
  -H 'X-Service: users'
```
