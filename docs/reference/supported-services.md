# Supported services

Reference. What this version answers, and how.

## Classic S7: `S7Server`

| Service | Answer |
|---|---|
| Read variables | Yes, up to the negotiated length |
| Write variables | If the policy allows it |
| Status lists 0x0000, 0x0011, 0x001C, 0x0131, 0x0132, 0x0232, 0x0424 | Yes. `statusList` adds others |
| Read the clock | Yes |
| Set the clock | If the policy allows it |
| Count, list and describe blocks | The data blocks of the memory |
| Stop, warm restart, cold restart | If the policy allows it. Only the reported state changes |
| Password | Error 0x8104 |
| Upload, download, delete | Error 0x8104 |
| Subscriptions to data blocks (cyclic data) | Yes: the values, then each change. `subscriptions` limits them |
| Alarms | Error 0x8104 |
| Read of a data block with the short address form 0xB0 | Yes |
| Write with the short address form 0xB0 | Return code 0x05 |

| Element sizes in an address | Areas | Transport size of the values in an answer |
|---|---|---|
| BIT, one bit at a time | Data blocks, instance data blocks, markers, inputs, outputs, periphery | 3 |
| BYTE, WORD, DWORD, DINT | The same areas, at an octet border | 4 |
| INT | The same areas, at an octet border | 5 |
| REAL | The same areas, at an octet border | 7 |
| CHAR | The same areas, at an octet border | 9 |
| TIMER, COUNTER | Timers, counters | 9 |

The length counts bits for the transport sizes 3, 4 and 5, and octets for 7 and 9.

Each job sees one state of the memory. A write of several items is not one unit: each item has its own result.

## S7comm-plus: `S7PlusServer`

| Service | Answer |
|---|---|
| List the data blocks, the tags and their types | Yes |
| Read variables | Yes |
| Write variables | If the policy allows it |
| Subscriptions | Yes: the values, then each change. `subscriptions` limits them |
| Identity, operating state, clock | Yes |
| Set the clock, stop, start | If the policy allows it. Only the reported state changes |
| Password, user with password | Yes, if the server has one |
| Clients without TLS | Refused, unless `weakestSecurity` permits them |
| Addresses, blocks, alarms, other services | Refused |
