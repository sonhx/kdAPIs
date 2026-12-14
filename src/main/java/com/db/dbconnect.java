package com.db;


import java.sql.Connection;
import java.sql.DriverManager;

/**
 * @deprecated Legacy unpooled static-connection helper. Inject Spring-managed
 *             {@code JdbcTemplate} (IQA) or {@code evidenceJdbcTemplate} (kiemdinh) instead.
 */
@Deprecated
public class dbconnect {
	public static Connection conn=null;
	public static int notifythread_ready=0;
	boolean LOCAL=true;
	public int result=0;
	public String res=null;
	public static String DB = "jdbc/KD";
	
	public dbconnect(){
        try{
 			if(conn==null || conn.isClosed() || !conn.isValid(2)){
				System.out.println("DB : Connecting to database.....");
//	            Class.forName("com.microsoft.jdbc.sqlserver.SQLServerDriver"); 
	            Class.forName("com.microsoft.sqlserver.jdbc.SQLServerDriver"); 
	            
	            String url = System.getProperty("KD_DB_URL", System.getenv("KD_DB_URL"));
	            String user = System.getProperty("KD_DB_USER", System.getenv("KD_DB_USER"));
	            String pass = System.getProperty("KD_DB_PASS", System.getenv("KD_DB_PASS"));
	            if (url == null || url.isEmpty()) {
	            	url = LOCAL
	            			? "jdbc:sqlserver://localhost:1433;DatabaseName=kiemdinh;encrypt=false;"
	            			: "jdbc:sqlserver://10.99.3.102:1433;DatabaseName=kiemdinh;encrypt=false;";
	            }
	            if (user == null || user.isEmpty()) user = System.getenv("DB_EVIDENCE_USERNAME");
	            if (pass == null || pass.isEmpty()) pass = System.getenv("DB_EVIDENCE_PASSWORD");
	            conn = DriverManager.getConnection(url, user, pass);
	
	            if(conn!=null){
	            	result=0;
	            	System.out.println("DB Kiemdinh: Ket noi thanh cong");
	            }else{
	            	result=-1;
	            	System.out.println("DB Kiemdinh: Ket noi that bai");
	            }
			}else{
				result=-2;
				//System.out.println("Connect to database ready before");
			}
        } catch (Exception e){
            e.printStackTrace();
            res=e.toString();
            result=-3;
        } 	 
	}
}
