## PUT http://localhost:34205/echo → 200 OK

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
date: Mon, 30 Nov 2026 10:36:14 GMT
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
curl 'http://localhost:34205/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
