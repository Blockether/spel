## PUT http://localhost:38349/echo → 200 OK

### Request Body
```json
{
  "name": "Eve Updated"
}
```

### Response Headers
```
content-length: 61
content-type: application/json
date: Thu, 10 Dec 2026 01:50:29 GMT
```

### Response Body
```json
{
  "method": "PUT",
  "path": "/echo",
  "body": {
    "name": "Eve Updated"
  }
}
```

### cURL
```bash
curl 'http://localhost:38349/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
