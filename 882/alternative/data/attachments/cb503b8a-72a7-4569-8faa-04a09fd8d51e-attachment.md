## PATCH http://localhost:39287/echo → 200 OK

### Request Body
```json
{
  "email": "eve@new.com"
}
```

### Response Headers
```
content-length: 64
content-type: application/json
date: Fri, 04 Dec 2026 11:37:38 GMT
```

### Response Body
```json
{
  "method": "PATCH",
  "path": "/echo",
  "body": {
    "email": "eve@new.com"
  }
}
```

### cURL
```bash
curl 'http://localhost:39287/echo' \
  -X PATCH \
  -d '{
  "email": "eve@new.com"
}'
```
