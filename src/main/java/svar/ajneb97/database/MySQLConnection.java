package svar.ajneb97.database;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import svar.ajneb97.ServerVariables;
import svar.ajneb97.managers.MessagesManager;
import svar.ajneb97.managers.VariablesManager;
import svar.ajneb97.model.ServerVariablesListVariable;
import svar.ajneb97.model.ServerVariablesPlayer;
import svar.ajneb97.model.ServerVariablesStringVariable;
import svar.ajneb97.model.structure.ValueType;
import svar.ajneb97.model.structure.Variable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

public class MySQLConnection {

    private ServerVariables plugin;
    private HikariConnection connection;
    private final Queue<Runnable> writeQueue = new ConcurrentLinkedQueue<>();
    private final Object writeLock = new Object();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private BukkitTask writeTask;
    private boolean shuttingDown;

    public MySQLConnection(ServerVariables plugin){
        this.plugin = plugin;
    }

    public void setupMySql(){
        FileConfiguration config = plugin.getConfigsManager().getMainConfigManager().getConfigFile().getConfig();
        try {
            connection = new HikariConnection(config);
            createTables();
            startWriteWorker();
            Bukkit.getConsoleSender().sendMessage(MessagesManager.getLegacyColoredMessage(plugin.prefix+" &aSuccessfully connected to the Database."));
        }catch(Exception e) {
            Bukkit.getConsoleSender().sendMessage(MessagesManager.getLegacyColoredMessage(plugin.prefix+" &cError while connecting to the Database."));
        }
    }

    public Connection getConnection() throws SQLException {
        if(connection == null){
            throw new SQLException("MySQL connection is not initialized");
        }
        return connection.getHikari().getConnection();
    }

    private void enqueue(Runnable task){
        synchronized(writeLock){
            if(shuttingDown){
                return;
            }
            writeQueue.add(task);
            if(writeTask == null || writeTask.isCancelled()){
                startWriteWorkerLocked();
            }
        }
    }

    private void startWriteWorker(){
        synchronized(writeLock){
            startWriteWorkerLocked();
        }
    }

    private void startWriteWorkerLocked(){
        if(shuttingDown || (writeTask != null && !writeTask.isCancelled())){
            return;
        }
        writeTask = new BukkitRunnable(){
            @Override
            public void run(){
                if(shuttingDown || !draining.compareAndSet(false,true)){
                    return;
                }
                try{
                    Runnable queuedTask;
                    while((queuedTask = writeQueue.poll()) != null){
                        runWriteTask(queuedTask);
                    }
                }finally{
                    draining.set(false);
                }
            }
        }.runTaskTimerAsynchronously(plugin,1L,1L);
    }

    private void runWriteTask(Runnable task){
        try{
            task.run();
        }catch(Exception e){
            e.printStackTrace();
        }
    }

    public void shutdown(){
        synchronized(writeLock){
            shuttingDown = true;
            if(writeTask != null){
                writeTask.cancel();
                writeTask = null;
            }
        }

        while(draining.get()){
            try{
                Thread.sleep(1);
            }catch(InterruptedException e){
                Thread.currentThread().interrupt();
                break;
            }
        }

        Runnable queuedTask;
        while((queuedTask = writeQueue.poll()) != null){
            runWriteTask(queuedTask);
        }

        synchronized(writeLock){
            if(connection != null){
                connection.disable();
                connection = null;
            }
        }
    }

    public void createTables() {
        try(Connection connection = getConnection()){
            PreparedStatement statement1 = connection.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS servervariables_players" +
                    " (UUID varchar(36) NOT NULL, " +
                    " PLAYER_NAME varchar(50), " +
                    " PRIMARY KEY ( UUID ))"
            );
            statement1.executeUpdate();
            PreparedStatement statement2 = connection.prepareStatement(
                    "CREATE TABLE IF NOT EXISTS servervariables_players_variables" +
                    " (ID int NOT NULL AUTO_INCREMENT, " +
                    " UUID varchar(36) NOT NULL, " +
                    " NAME varchar(100), " +
                    " VALUE text, " +
                    " PRIMARY KEY ( ID ), " +
                    " FOREIGN KEY (UUID) REFERENCES servervariables_players(UUID))");
            statement2.executeUpdate();
        } catch (SQLException e) {
            e.printStackTrace();
        }
    }

    public ServerVariablesPlayer getPlayer(String uuid){
        VariablesManager variablesManager = plugin.getVariablesManager();
        ServerVariablesPlayer player = null;
        try(Connection connection = getConnection()){
            PreparedStatement statement = connection.prepareStatement(
                    "SELECT servervariables_players.UUID, servervariables_players.PLAYER_NAME, " +
                            "servervariables_players_variables.NAME, " +
                            "servervariables_players_variables.VALUE " +
                            "FROM servervariables_players LEFT JOIN servervariables_players_variables " +
                            "ON servervariables_players.UUID = servervariables_players_variables.UUID " +
                            "WHERE servervariables_players.UUID = ?");

            statement.setString(1, uuid);
            ResultSet result = statement.executeQuery();

            boolean firstFind = true;
            while(result.next()){
                String playerName = result.getString("PLAYER_NAME");
                String variableName = result.getString("NAME");
                String variableValue = result.getString("VALUE");
                if(firstFind){
                    firstFind = false;
                    player = new ServerVariablesPlayer(UUID.fromString(uuid),playerName,new HashMap<>());
                }
                if(variableName != null && variableValue != null){
                    Variable variable = variablesManager.getVariable(variableName);
                    if(variable == null) {
                        continue;
                    }

                    if(variable.getValueType().equals(ValueType.LIST)){
                        player.addVariable(new ServerVariablesListVariable(variableName,new ArrayList<>(Arrays.asList(variableValue.split("\\|")))));
                    }else{
                        player.addVariable(new ServerVariablesStringVariable(variableName,variableValue));
                    }
                }
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return player;
    }

    // Synchronous name -> UUID resolve, used only on the offline-fallback path.
    // Mirrors getPlayer being called synchronously inside manageJoin.
    public String getUUIDByName(String playerName){
        try(Connection connection = getConnection()){
            PreparedStatement statement = connection.prepareStatement(
                    "SELECT UUID FROM servervariables_players WHERE PLAYER_NAME=? LIMIT 1");
            statement.setString(1, playerName);
            ResultSet result = statement.executeQuery();
            if(result.next()){
                return result.getString("UUID");
            }
        } catch (SQLException e) {
            e.printStackTrace();
        }
        return null;
    }

    public void createPlayer(ServerVariablesPlayer player){
        final String uuid = player.getUuid().toString();
        final String playerName = player.getName();
        enqueue(() -> {
            try(Connection connection = getConnection()){
                try(PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO servervariables_players " +
                                "(UUID, PLAYER_NAME) VALUE (?,?) " +
                                "ON DUPLICATE KEY UPDATE `UUID` = `UUID`")){
                    statement.setString(1,uuid);
                    statement.setString(2,playerName);
                    statement.executeUpdate();
                }
            }catch(SQLException e){
                e.printStackTrace();
            }
        });
    }

    public void updatePlayerName(ServerVariablesPlayer player){
        final String uuid = player.getUuid().toString();
        final String playerName = player.getName();
        enqueue(() -> {
            try(Connection connection = getConnection()){
                try(PreparedStatement statement = connection.prepareStatement(
                        "UPDATE servervariables_players SET " +
                                "PLAYER_NAME=? WHERE UUID=?")){
                    statement.setString(1,playerName);
                    statement.setString(2,uuid);
                    statement.executeUpdate();
                }
            }catch(SQLException e){
                e.printStackTrace();
            }
        });
    }

    public void updateVariable(ServerVariablesPlayer player,String variable,String value){
        final String uuid = player.getUuid().toString();
        final String playerName = player.getName();
        final String variableName = variable;
        final String variableValue = value;
        enqueue(() -> {
            try(Connection connection = getConnection()){
                boolean originalAutoCommit = connection.getAutoCommit();
                SQLException transactionException = null;
                connection.setAutoCommit(false);
                try{
                    try(PreparedStatement statement = connection.prepareStatement(
                            "INSERT INTO servervariables_players " +
                                    "(UUID, PLAYER_NAME) VALUE (?,?) " +
                                    "ON DUPLICATE KEY UPDATE `UUID` = `UUID`")){
                        statement.setString(1,uuid);
                        statement.setString(2,playerName);
                        statement.executeUpdate();
                    }

                    int updated;
                    try(PreparedStatement statement = connection.prepareStatement(
                            "UPDATE servervariables_players_variables SET " +
                                    "VALUE=? WHERE UUID=? AND NAME=?")){
                        statement.setString(1,variableValue);
                        statement.setString(2,uuid);
                        statement.setString(3,variableName);
                        updated = statement.executeUpdate();
                    }

                    if(updated == 0){
                        try(PreparedStatement statement = connection.prepareStatement(
                                "INSERT INTO servervariables_players_variables " +
                                        "(UUID, NAME, VALUE) VALUE (?,?,?)")){
                            statement.setString(1,uuid);
                            statement.setString(2,variableName);
                            statement.setString(3,variableValue);
                            statement.executeUpdate();
                        }
                    }

                    connection.commit();
                }catch(SQLException e){
                    transactionException = e;
                    try{
                        connection.rollback();
                    }catch(SQLException rollbackException){
                        transactionException.addSuppressed(rollbackException);
                    }
                }finally{
                    try{
                        connection.setAutoCommit(originalAutoCommit);
                    }catch(SQLException restoreException){
                        if(transactionException == null){
                            transactionException = restoreException;
                        }else{
                            transactionException.addSuppressed(restoreException);
                        }
                    }
                }
                if(transactionException != null){
                    throw transactionException;
                }
            }catch(SQLException e){
                e.printStackTrace();
            }
        });
    }

    public void resetVariable(ServerVariablesPlayer player,String variable,boolean all){
        final String uuid = all ? null : player.getUuid().toString();
        final String variableName = variable;
        enqueue(() -> {
            try(Connection connection = getConnection()){
                try(PreparedStatement statement = all ? connection.prepareStatement(
                        "DELETE FROM servervariables_players_variables " +
                                "WHERE NAME=?") : connection.prepareStatement(
                        "DELETE FROM servervariables_players_variables " +
                                "WHERE UUID=? AND NAME=?")){
                    if(all){
                        statement.setString(1,variableName);
                    }else{
                        statement.setString(1,uuid);
                        statement.setString(2,variableName);
                    }
                    statement.executeUpdate();
                }
            }catch(SQLException e){
                e.printStackTrace();
            }
        });
    }
}
