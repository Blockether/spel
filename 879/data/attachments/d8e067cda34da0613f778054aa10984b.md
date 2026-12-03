## DELETE http://localhost:41771/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 03 Dec 2026 15:52:29 GMT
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
curl 'http://localhost:41771/echo' \
  -X DELETE
```
