package com.monindo.protocol.s7comm.server;

import com.monindo.protocol.s7comm.S7Data;
import com.monindo.protocol.s7comm.codec.Cotp;
import com.monindo.protocol.s7comm.codec.Pdu;
import com.monindo.protocol.s7comm.codec.Setup;
import com.monindo.protocol.s7comm.codec.UserData;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;

/** A client that sends exactly what a test gives. */
@SuppressWarnings("exports") // test code: the codec types are those of the module under test
public final class Wire implements AutoCloseable {

    private final Socket socket;
    private final DataInputStream in;
    private Cotp.Joiner joiner = new Cotp.Joiner(8_192);

    public Wire(InetSocketAddress server) throws IOException {
        socket = new Socket(server.getAddress(), server.getPort());
        socket.setSoTimeout(5_000);
        in = new DataInputStream(socket.getInputStream());
    }

    /** A client after the negotiation. */
    public static Wire open(InetSocketAddress server) throws IOException {
        Wire w = new Wire(server);
        w.connect(10);
        w.setup(8, 480);
        return w;
    }

    public Cotp.Connect connect(int tpduSize) throws IOException {
        tpdu(new Cotp.Connect(false, 0, 0x1234, tpduSize, S7Data.ofHex("0100"), S7Data.ofHex("0102")).encode());
        return (Cotp.Connect) receive();
    }

    public Setup setup(int jobs, int pduLength) throws IOException {
        return Setup.decode(ask(Pdu.job(new Setup(jobs, jobs, pduLength).encode(), S7Data.empty())).parameters());
    }

    public void raw(byte[] octets) throws IOException {
        socket.getOutputStream().write(octets);
        socket.getOutputStream().flush();
    }

    public void tpdu(S7Data tpdu) throws IOException {
        byte[] b = new byte[tpdu.length() + 4];
        b[0] = 3;
        b[2] = (byte) (b.length >> 8);
        b[3] = (byte) b.length;
        System.arraycopy(tpdu.bytes(), 0, b, 4, tpdu.length());
        raw(b);
    }

    public Cotp receive() throws IOException {
        in.readUnsignedShort();
        return Cotp.decode(S7Data.of(in.readNBytes(in.readUnsignedShort() - 4)));
    }

    public void send(Pdu pdu) throws IOException {
        for (S7Data t : Cotp.split(pdu.encode(), 1_024)) {
            tpdu(t);
        }
    }

    public Pdu answer() throws IOException {
        S7Data message;
        do {
            message = joiner.add((Cotp.Data) receive());
        } while (message == null);
        return Pdu.decode(message);
    }

    public Pdu ask(Pdu pdu) throws IOException {
        send(pdu);
        return answer();
    }

    public UserData ask(UserData request) throws IOException {
        return UserData.decode(ask(request.pdu(7)));
    }

    /** Whether the server closed the connection; it drops what comes before the end. */
    public boolean closed() {
        try {
            while (in.read() >= 0) {
                continue;
            }
            return true;
        } catch (java.net.SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
