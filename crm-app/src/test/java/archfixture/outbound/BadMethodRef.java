package archfixture.outbound;

/** 反例 X1：方法引用 http::send（不是直接调用），也没问闸门 */
public class BadMethodRef {
  Object go(java.net.http.HttpClient h, java.net.http.HttpRequest r) throws Exception {
    java.util.function.BiFunction<java.net.http.HttpRequest, java.net.http.HttpResponse.BodyHandler<Void>, java.util.concurrent.CompletableFuture<java.net.http.HttpResponse<Void>>> f = h::sendAsync;
    return f.apply(r, java.net.http.HttpResponse.BodyHandlers.discarding());
  }
}
