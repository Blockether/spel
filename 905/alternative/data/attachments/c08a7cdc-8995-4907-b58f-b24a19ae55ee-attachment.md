## DELETE http://localhost:32873/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 11 Dec 2026 13:08:27 GMT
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
curl 'http://localhost:32873/echo' \
  -X DELETE
```
