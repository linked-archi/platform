FROM alpine:3.22@sha256:49340b346798875b5592e5d420241f2f9cfba5f47e62ebb1446a1b34734e898f

RUN apk add --no-cache git openssh-server && \
    adduser -D -s /bin/sh git && passwd -d git && mkdir -p /run/sshd /git

COPY containers/qualification-git.sh /usr/local/bin/qualification-git
COPY containers/qualification-git-command.sh /usr/local/bin/qualification-git-command
RUN chmod 755 /usr/local/bin/qualification-git /usr/local/bin/qualification-git-command

EXPOSE 2222
ENTRYPOINT ["/usr/local/bin/qualification-git"]
