# Error codes

Reference. What the server answers when it refuses.

## Return codes of one item

| Code | When |
|---|---|
| 0x01 | The write handler refused, failed or was late |
| 0x03 | The access policy does not allow the write |
| 0x05 | The address is past the end, the area does not exist, or the address has another form |
| 0x06 | The element size is unknown |
| 0x07 | The length of the value does not fit the address, or a timer size is used in another area |
| 0x0A | The data block does not exist |

## Errors of a whole job

| Code | When |
|---|---|
| 0x8104 | The server does not have the service |
| 0x8302 | Too many writes of this connection wait |
| 0x8401 | The next part of an answer is not available |
| 0x8500 | The answer would be too long, or the job does not decode |
| 0x8703 | The access policy does not allow a stop or a start |
| 0xD209 | The block does not exist |
| 0xD241 | The access policy does not allow the clock setting |
| 0xD401, 0xD402 | The status list or its index does not exist |
| 0xDC01 | The new time is not valid |

A message that breaks the connection protocol gets no answer: the server closes the connection.
