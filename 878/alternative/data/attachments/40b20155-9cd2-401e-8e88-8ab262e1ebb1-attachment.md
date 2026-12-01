## PUT http://localhost:39889/echo → 200 OK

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
date: Tue, 01 Dec 2026 23:12:26 GMT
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
curl 'http://localhost:39889/echo' \
  -X PUT \
  -d '{
  "name": "Eve Updated"
}'
```
