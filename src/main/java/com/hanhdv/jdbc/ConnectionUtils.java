package com.hanhdv.jdbc;

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/**
 * @deprecated Inject Spring-managed {@code JdbcTemplate} (IQA) or
 *             {@code @Qualifier("evidenceJdbcTemplate") JdbcTemplate} (kiemdinh) instead.
 */
@Deprecated
public class ConnectionUtils {

	private static volatile DataSource evidenceDataSource;

	public static void setEvidenceDataSource(DataSource dataSource) {
		evidenceDataSource = dataSource;
	}

	/**
	 * Returns a pooled connection to the {@code kiemdinh} database when running inside Spring,
	 * falling back to legacy {@link SQLServerConnUtils_SQLJDBC#getSQLServerConnection()} only outside Spring.
	 */
	public static Connection getMyConnection() throws SQLException, ClassNotFoundException {
		DataSource ds = evidenceDataSource;
		if (ds != null) {
			return ds.getConnection();
		}
		return SQLServerConnUtils_SQLJDBC.getSQLServerConnection();
	}

	public static Connection getMyTNTHConnection() throws SQLException, ClassNotFoundException {
		return SQLServerConnUtils_SQLJDBC.getSQLServerTNTHConnection();
	}
}
