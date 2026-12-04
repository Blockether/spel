## DELETE http://localhost:33093/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 04 Dec 2026 14:44:30 GMT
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
curl 'http://localhost:33093/echo' \
  -X DELETE
```
