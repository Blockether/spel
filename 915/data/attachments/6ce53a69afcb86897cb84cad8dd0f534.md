## DELETE http://localhost:37101/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 17 Dec 2026 10:10:44 GMT
```

### Response Body
```json
{
  "method": "DELETE",
  "path": "/echo"
}
```

### cURL
```bash
curl 'http://localhost:37101/echo' \
  -X DELETE
```
