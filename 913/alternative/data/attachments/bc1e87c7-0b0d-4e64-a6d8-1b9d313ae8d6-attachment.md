## DELETE http://localhost:43099/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 17 Dec 2026 07:38:26 GMT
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
curl 'http://localhost:43099/echo' \
  -X DELETE
```
