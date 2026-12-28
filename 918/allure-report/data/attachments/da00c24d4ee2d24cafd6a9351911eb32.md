## PUT http://localhost:36969/echo → 200 OK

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
date: Mon, 28 Dec 2026 18:19:17 GMT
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
curl 'http://localhost:36969/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
