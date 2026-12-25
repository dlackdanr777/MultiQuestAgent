import unittest
from unittest.mock import patch
import observe as o

class ProbeTest(unittest.TestCase):
    def test_local(self):
        for x in ("10.1.2.3","172.16.0.1","127.0.0.1","192.168.1.1"):
            self.assertEqual(o.address(x),x)
        for x in ("8.8.8.8","169.254.169.254","172.32.0.5","host","::1"):
            with self.assertRaises(ValueError): o.address(x)

    def test_mask(self):
        row=o.select(dict(serial="PRIVATE",deviceName="PRIVATE",classroomDisplay=dict(state="=PRIVATE"),
                          streamGeneration=2,encoderCadence=dict(generation=1,width=800)))
        self.assertEqual(len(row)+2,len(o.FIELDS))
        self.assertNotIn("PRIVATE",str(row))
        self.assertNotIn(800,row)
        self.assertEqual(row[-1],"UNVERIFIED")

    def test_no_heartbeat(self):
        with patch.object(o,"HTTPConnection") as client:
            c=client.return_value
            response=c.getresponse.return_value
            response.status=200
            response.read.return_value=b'{"classroomDisplay":{"held":true}}'
            o.fetch("127.0.0.1")
            c.request.assert_called_once_with("GET","/status",headers={"Connection":"close"})
            c.close.assert_called_once()
            response.status=302
            with self.assertRaises(ValueError): o.fetch("127.0.0.1")

if __name__=="__main__": unittest.main()
