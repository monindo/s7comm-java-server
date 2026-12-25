# Troubleshoot

How-to guide. Find the symptom, then do what the table says.

| Symptom | Likely cause | What to do |
|---|---|---|
| `start` fails: permission denied | Port 102 needs a permission | Give the program the permission, or redirect the port |
| `start` fails: address in use | Another server uses the port | Stop the other server |
| Clients cannot connect | The server is bound to the loopback address, or a firewall | Bind the address of the network. Open port 102 |
| Connections close at once | `allowPeers`, `connections` or `connectionsPerPeer` | Read the `SECURITY_REFUSED` event: it names the setting |
| Writes get the code 0x03 | The default policy | [Allow changes](allow-changes.md) |
| Writes get the code 0x01 | The write handler refused, failed or was late | Read the `HANDLER_ERROR` event |
| Reads get the code 0x0A | The memory does not have the data block | Add it with `dataBlock` |
| Reads get the code 0x05 | Past the end, or the memory does not have the area | Make the block larger, or add the area |
| Error 0x8500 | The answer is longer than the negotiated length | Read less, or raise `pduLength` |
| A connection closes after ten minutes | No traffic | Raise `idleTimeout` |

The [diagnostic events](observe-the-server.md) usually give the cause at once.
