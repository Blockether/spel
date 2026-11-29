## PUT http://localhost:42401/echo → 200 OK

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
date: Sun, 29 Nov 2026 14:07:19 GMT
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
curl 'http://localhost:42401/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
