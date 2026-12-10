## GET http://localhost:38349/echo?id=1 → 200 OK

### Response Headers
```
content-length: 46
content-type: application/json
date: Thu, 10 Dec 2026 01:50:29 GMT
```

### Response Body
```json
{
  "method": "GET",
  "path": "/echo",
  "query": "id=1"
}
```

### cURL
```bash
curl 'http://localhost:38349/echo?id=1'
```
