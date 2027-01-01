package lab.macpilot;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import javax.net.SocketFactory;

/** Keep the TCP Binding socket open while connecting from the same local endpoint. */
final class TcpOpen implements AutoCloseable {
    static final String SERVER = "stunserver2025.stunprotocol.org";
    private final SocketFactory factory;
    private final Socket binding;
    private Socket outgoing;
    private boolean closed;

    TcpOpen(SocketFactory factory) throws IOException {
        this.factory = factory;
        binding = factory.createSocket();
    }

    InetSocketAddress discover(InetSocketAddress server) throws IOException {
        binding.setReuseAddress(true);
        binding.connect(server, 3200);
        binding.setSoTimeout(2000);
        byte[] request = StunBinding.request();
        binding.getOutputStream().write(request);
        DataInputStream input = new DataInputStream(binding.getInputStream());
        byte[] frame = new byte[2068];
        input.readFully(frame,0,20);
        int length = ByteBuffer.wrap(frame).getShort(2) & 65535;
        if (length>2048 || length%4!=0) throw new IOException("bad length");
        input.readFully(frame,20,length);
        Long result = StunBinding.decode(request,frame,20+length);
        if (result==null) throw new IOException("bad binding");
        int port = (int)(result & 65535);
        InetAddress address = InetAddress.getByAddress(ByteBuffer.allocate(4)
                .putInt((int)(result >>> 16)).array());
        if (!TcpTarget.allowed(address,true) || port<1024) throw new IOException("bad mapping");
        synchronized (this) {
            if (closed) throw new SocketException();
            outgoing = factory.createSocket();
            outgoing.setReuseAddress(true);
            outgoing.bind(binding.getLocalSocketAddress());
        }
        return new InetSocketAddress(address,port);
    }

    synchronized Socket outgoing() throws SocketException {
        if (closed || outgoing==null || !outgoing.isBound()) throw new SocketException();
        return outgoing;
    }

    @Override public synchronized void close() {
        closed = true;
        try { binding.close(); } catch (IOException ignored) {}
        try { if (outgoing!=null) outgoing.close(); } catch (IOException ignored) {}
    }
}
