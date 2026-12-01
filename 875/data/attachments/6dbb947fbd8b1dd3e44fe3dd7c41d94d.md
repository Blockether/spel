## DELETE http://localhost:45275/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Tue, 01 Dec 2026 15:50:56 GMT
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
curl 'http://localhost:45275/echo' \
  -X DELETE
```
