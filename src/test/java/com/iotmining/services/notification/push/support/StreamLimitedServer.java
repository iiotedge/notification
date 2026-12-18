package com.iotmining.services.notification.push.support;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersFrame;
import io.netty.handler.codec.http2.Http2DataFrame;
import io.netty.handler.codec.http2.Http2FrameCodecBuilder;
import io.netty.handler.codec.http2.Http2HeadersFrame;
import io.netty.handler.codec.http2.Http2MultiplexHandler;
import io.netty.handler.codec.http2.Http2Settings;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.util.ReferenceCountUtil;

import javax.net.ssl.SSLException;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** An HTTP/2 server that allows a few streams per connection and answers each request after a delay. */
public final class StreamLimitedServer implements AutoCloseable {

    /** Request header with the delay of the answer in milliseconds. */
    public static final String DELAY = "x-delay";

    public final AtomicInteger connections = new AtomicInteger();
    public final AtomicInteger requests = new AtomicInteger();
    public final AtomicInteger open = new AtomicInteger();
    public final AtomicInteger mostOpen = new AtomicInteger();

    private final EventLoopGroup group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    private final Channel channel;

    public StreamLimitedServer(long maxStreams) throws SSLException {
        SslContext tls = SslContextBuilder.forServer(TestTls.keyManagers())
                .applicationProtocolConfig(new ApplicationProtocolConfig(Protocol.ALPN,
                        SelectorFailureBehavior.NO_ADVERTISE, SelectedListenerFailureBehavior.ACCEPT,
                        ApplicationProtocolNames.HTTP_2))
                .build();
        channel = new ServerBootstrap().group(group).channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel connection) {
                        connections.incrementAndGet();
                        connection.pipeline().addLast(tls.newHandler(connection.alloc()),
                                Http2FrameCodecBuilder.forServer().initialSettings(
                                        Http2Settings.defaultSettings().maxConcurrentStreams(maxStreams)).build(),
                                new Http2MultiplexHandler(new ChannelInitializer<>() {
                                    @Override
                                    protected void initChannel(Channel stream) {
                                        stream.pipeline().addLast(new Answer());
                                    }
                                }));
                    }
                })
                .bind("localhost", 0).syncUninterruptibly().channel();
    }

    public String url() {
        return "https://localhost:" + ((InetSocketAddress) channel.localAddress()).getPort();
    }

    @Override
    public void close() {
        channel.close();
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
    }

    private final class Answer extends ChannelInboundHandlerAdapter {

        private long delay;

        @Override
        public void channelRead(ChannelHandlerContext context, Object frame) {
            boolean complete = false;
            if (frame instanceof Http2HeadersFrame headers) {
                requests.incrementAndGet();
                mostOpen.accumulateAndGet(open.incrementAndGet(), Math::max);
                delay = headers.headers().getLong(DELAY, 0);
                complete = headers.isEndStream();
            } else if (frame instanceof Http2DataFrame data) {
                complete = data.isEndStream();
            }
            ReferenceCountUtil.release(frame);
            if (complete) {
                context.executor().schedule(() -> {
                    open.decrementAndGet();
                    context.writeAndFlush(new DefaultHttp2HeadersFrame(
                            new DefaultHttp2Headers().status("200"), true));
                }, delay, TimeUnit.MILLISECONDS);
            }
        }
    }
}
