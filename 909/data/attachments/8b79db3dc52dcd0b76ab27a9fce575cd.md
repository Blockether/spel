## DELETE http://localhost:44281/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 11 Dec 2026 23:38:43 GMT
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
curl 'http://localhost:44281/echo' \
  -X DELETE
```
