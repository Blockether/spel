## PUT http://localhost:35993/echo → 200 OK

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
date: Thu, 17 Dec 2026 10:10:48 GMT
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
curl 'http://localhost:35993/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
