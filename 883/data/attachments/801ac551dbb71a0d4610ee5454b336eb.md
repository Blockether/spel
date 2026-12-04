## DELETE http://localhost:43535/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 04 Dec 2026 14:44:26 GMT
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
curl 'http://localhost:43535/echo' \
  -X DELETE
```
