## PUT http://localhost:46251/echo → 200 OK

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
date: Wed, 09 Dec 2026 20:53:28 GMT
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
curl 'http://localhost:46251/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
