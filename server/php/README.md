# PHP/MySQL relay setup

1. Create a MySQL database and a database user on the hosting account. Grant that
   user permission to create tables and to read/write rows in the database.
2. Upload the contents of this directory to a PHP 8.1+ HTTPS directory on the
   host, for example `public_html/ftf/`. Ensure the PHP PDO MySQL extension is
   enabled.
3. Copy `config.example.php` to `config.php` on the host only. Set the database
   host, database name, username, and password there. Set `pairing_pepper` to a
   random value of at least 32 characters (for example, generate one with
   `php -r 'echo bin2hex(random_bytes(32)), PHP_EOL;'`); do not commit or share
   `config.php`.
4. Open `https://YOUR_DOMAIN/ftf/api.php` in a browser. The first request creates
   the relay tables from `schema.sql`; a successful response includes
   `"database":"ready"`.

The database itself must exist before this step. Table creation is automatic,
but the configured database user must have permission to create tables. The
`.htaccess` file blocks direct web access to the config and schema files. The
Android app currently defaults to `https://case-up.pro/ftf/api.php`; if the
relay is hosted at a different URL, build with `-PrelayApiUrl=https://HOST/PATH/api.php`.
