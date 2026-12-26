package qg.qgent.support;

import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.mysql.cj.jdbc.MysqlDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Assumptions;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 使用独立临时 MySQL 库测试真实 Mapper，关闭时删除该库。 */
public final class IsolatedMysql implements AutoCloseable {
    private final String serverUrl;
    private final String database;
    private final String databaseUrl;
    private final String username;
    private final String password;
    private final SqlSession session;
    private final MysqlDataSource dataSource;

    public IsolatedMysql(Class<?>... mappers) throws Exception {
        password = System.getenv("QGENTS_TEST_MYSQL_PASSWORD");
        Assumptions.assumeTrue(password != null && !password.isBlank(), "需要隔离 MySQL 测试凭证");
        username = env("QGENTS_TEST_MYSQL_USER", "root");
        String host = env("QGENTS_TEST_MYSQL_HOST", "127.0.0.1");
        String port = env("QGENTS_TEST_MYSQL_PORT", "13306");
        String base = "jdbc:mysql://" + host + ":" + port + "/";
        String options = "?serverTimezone=UTC&allowMultiQueries=true&characterEncoding=utf8";
        serverUrl = base + options;
        database = "qgents_service_test_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(serverUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String url = base + database + options;
        databaseUrl = url;
        try (var connection = DriverManager.getConnection(url, username, password);
             var statement = connection.createStatement()) {
            statement.execute(Files.readString(Path.of("src/main/resources/db/qgents_schema.sql")));
        }
        dataSource = new MysqlDataSource();
        dataSource.setURL(url);
        dataSource.setUser(username);
        dataSource.setPassword(password);
        var configuration = MapperTestSupport.configuration(mappers);
        configuration.setEnvironment(new Environment("isolated-test", new JdbcTransactionFactory(), dataSource));
        session = new MybatisSqlSessionFactoryBuilder().build(configuration).openSession(true);
    }

    public SqlSessionTemplate transactionalSession(Class<?>... mappers) {
        var configuration = MapperTestSupport.configuration(mappers);
        configuration.setEnvironment(
            new Environment("isolated-spring-test", new SpringManagedTransactionFactory(), dataSource));
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
    }

    public TransactionTemplate transactions() {
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    public void seedPlanMembers() throws java.sql.SQLException {
        try (var statement = session.getConnection().createStatement()) {
            statement.execute("""
                INSERT INTO users(id,email,display_name,password_hash) VALUES (1,'a@example.org','A','unused');
                INSERT INTO projects(id,created_by,name) VALUES (1,1,'project');
                INSERT INTO topics(id,project_id,created_by,name) VALUES (1,1,1,'A'),(2,1,1,'B');
                INSERT INTO agents(id,project_id,name) VALUES (1,1,'A'),(2,1,'B');
                """);
        }
    }

    public <T> T mapper(Class<T> type) {
        return session.getMapper(type);
    }

    public long sessionSelectCount() throws SQLException {
        try (var statement = session.getConnection().createStatement();
             var result = statement.executeQuery("SHOW SESSION STATUS LIKE 'Com_select'")) {
            result.next();
            return result.getLong("Value");
        }
    }

    public Connection openConnection() throws SQLException {
        return DriverManager.getConnection(databaseUrl, username, password);
    }

    @Override
    public void close() throws Exception {
        session.close();
        try (var connection = DriverManager.getConnection(serverUrl, username, password);
             var statement = connection.createStatement()) {
            statement.execute("DROP DATABASE `" + database + "`");
        }
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
