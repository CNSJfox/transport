param(
	[string]$HostName = '127.0.0.1',
	[int]$Port = 25575,
	[string]$Password = 'harbor',
	[string]$Command = 'list'
)

$ErrorActionPreference = 'Stop'

function Send-RconPacket {
	param([System.Net.Sockets.NetworkStream]$Stream, [int]$Id, [int]$Type, [string]$Body)
	$bodyBytes = [System.Text.Encoding]::UTF8.GetBytes($Body)
	$length = 4 + 4 + $bodyBytes.Length + 2
	$buffer = New-Object byte[] ($length + 4)
	[BitConverter]::GetBytes([int]$length).CopyTo($buffer, 0)
	[BitConverter]::GetBytes([int]$Id).CopyTo($buffer, 4)
	[BitConverter]::GetBytes([int]$Type).CopyTo($buffer, 8)
	$bodyBytes.CopyTo($buffer, 12)
	$Stream.Write($buffer, 0, $buffer.Length)
	$Stream.Flush()
}

function Read-RconPacket {
	param([System.Net.Sockets.NetworkStream]$Stream)
	$lenBuf = New-Object byte[] 4
	$read = 0
	while ($read -lt 4) {
		$n = $Stream.Read($lenBuf, $read, 4 - $read)
		if ($n -le 0) { throw 'connection closed while reading length' }
		$read += $n
	}
	$length = [BitConverter]::ToInt32($lenBuf, 0)
	$buf = New-Object byte[] $length
	$read = 0
	while ($read -lt $length) {
		$n = $Stream.Read($buf, $read, $length - $read)
		if ($n -le 0) { throw 'connection closed while reading payload' }
		$read += $n
	}
	$id = [BitConverter]::ToInt32($buf, 0)
	$type = [BitConverter]::ToInt32($buf, 4)
	$body = [System.Text.Encoding]::UTF8.GetString($buf, 8, $length - 10)
	return [pscustomobject]@{ Id = $id; Type = $type; Body = $body }
}

$client = New-Object System.Net.Sockets.TcpClient
$client.Connect($HostName, $Port)
$stream = $client.GetStream()
$stream.ReadTimeout = 5000

Send-RconPacket -Stream $stream -Id 1 -Type 3 -Body $Password
$auth = Read-RconPacket -Stream $stream
if ($auth.Id -eq -1) { throw 'rcon auth failed' }

Send-RconPacket -Stream $stream -Id 2 -Type 2 -Body $Command
$response = Read-RconPacket -Stream $stream
Write-Output $response.Body

$client.Close()
