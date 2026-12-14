package com.hanhdv.jdbc;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * @deprecated Use Spring-managed HikariCP {@code DataSource}/{@code JdbcTemplate} beans
 *             ({@code dataSource} for IQA, {@code evidenceDataSource} for kiemdinh).
 */
@Deprecated
public class SQLServerConnUtils_SQLJDBC {
	// Kết nối vào SQLServer.
	 // (Sử dụng thư viện đi�?u khiển SQLJDBC)
	 public static Connection getSQLServerConnection()
	         throws SQLException, ClassNotFoundException {
		 
	     String hostName = System.getProperty("KD_DB_HOST", System.getenv().getOrDefault("KD_DB_HOST", "localhost"));
	     String sqlInstanceName = "MSSQLSERVER";
	     String database = "kiemdinh";
	     String userName = System.getProperty("KD_DB_USER", System.getenv("DB_EVIDENCE_USERNAME"));
	     String password = System.getProperty("KD_DB_PASS", System.getenv("DB_EVIDENCE_PASSWORD"));
	     return getSQLServerConnection(hostName, sqlInstanceName,
	             database, userName, password);
	 }
	 public static Connection getSQLServerTNTHConnection()
	         throws SQLException, ClassNotFoundException {
	     String hostName = System.getProperty("TNTH_DB_HOST", System.getenv().getOrDefault("TNTH_DB_HOST", "localhost"));
	     String sqlInstanceName = "MSSQLSERVER";
	     String database = "TNTH";
	     String userName = System.getProperty("TNTH_DB_USER", System.getenv("TNTH_DB_USER"));
	     String password = System.getProperty("TNTH_DB_PASS", System.getenv("TNTH_DB_PASS"));
	     return getSQLServerConnection(hostName, sqlInstanceName,
	             database, userName, password);
	 }
	 
	 public static Connection getSQLServerKiemdinhConnection()
			 throws SQLException, ClassNotFoundException {
		 String hostName = System.getProperty("KD_DB_HOST", System.getenv().getOrDefault("KD_DB_HOST", "localhost"));
		 String sqlInstanceName = "MSSQLSERVER";
		 String database = "kiemdinh";
		 String userName = System.getProperty("KD_DB_USER", System.getenv("DB_EVIDENCE_USERNAME"));
		 String password = System.getProperty("KD_DB_PASS", System.getenv("DB_EVIDENCE_PASSWORD"));
		 return getSQLServerConnection(hostName, sqlInstanceName,
				 database, userName, password);
	 }
	// Trư�?ng hợp sử dụng SQLServer.
	 // Và thư viện SQLJDBC.
	 public static Connection getSQLServerConnection(String hostName,
	         String sqlInstanceName, String database, String userName,
	         String password) throws ClassNotFoundException, SQLException {
	     // Khai báo class Driver cho DB SQLServer
	     // Việc này cần thiết với Java 5
	     // Java6 tự động tìm kiếm Driver thích hợp.
	     // Nếu bạn dùng Java6, thì ko cần dòng này cũng được.
	     Class.forName("com.microsoft.sqlserver.jdbc.SQLServerDriver");

	     // Cấu trúc URL Connection dành cho SQLServer
	     // Ví dụ:
	     // jdbc:sqlserver://ServerIp:1433/SQLEXPRESS;databaseName=simplehr
	     String connectionURL = "jdbc:sqlserver://" + hostName + ":1433"
	             + ";databaseName=" + database
	             + ";encrypt=false;";
       
	     Connection conn = DriverManager.getConnection(connectionURL, userName,
	             password);
	     return conn;
	 }
}
