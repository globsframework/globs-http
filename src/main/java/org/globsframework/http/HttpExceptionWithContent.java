package org.globsframework.http;

import org.globsframework.core.model.Glob;
import org.globsframework.json.GSonUtils;

/**
 * Answers an error status with a JSON body, the given Glob:
 * {@code throw new HttpExceptionWithContent(404, Error.TYPE.instantiate().set(Error.MESSAGE, "unknown"))}.
 */
public class HttpExceptionWithContent extends HttpException {
    private final Glob content;

    public HttpExceptionWithContent(int code, Glob content) {
        super(code, null);
        this.content = content;
    }

    public Glob getContent() {
        return content;
    }

    public String getOriginalMessage() {
        return content != null ? GSonUtils.encode(content, false) : null;
    }

}
